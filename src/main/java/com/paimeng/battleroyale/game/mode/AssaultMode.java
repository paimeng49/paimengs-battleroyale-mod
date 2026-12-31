package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.event.GameStateChangedEvent;
import com.paimeng.battleroyale.entity.BattleRoyaleBot;
import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.item.MedicationManager;
import com.paimeng.battleroyale.item.SpeedBoostManager;
import com.paimeng.battleroyale.match.MapQueue;
import com.paimeng.battleroyale.match.MatchRoom;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.team.TeamManager;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/** 注册的处理器共享；参赛资格、阵亡与复活状态均由各房间持有。 */
public final class AssaultMode implements GameModeHandler {
    public static final int ATTACK = 1, DEFEND = 2;
    private static final class State {
        final String ballot = UUID.randomUUID().toString();
        final Map<UUID, Integer> choices = new HashMap<>();
        final Map<UUID, Integer> assignments = new LinkedHashMap<>();
        final Set<UUID> active = new HashSet<>();
        final Set<UUID> eliminated = new HashSet<>();
        final Map<UUID, Integer> respawns = new HashMap<>();
        final Map<UUID, BattleRoyaleBot> activeBots = new LinkedHashMap<>();
        final Map<UUID, BotRespawn> botRespawns = new LinkedHashMap<>();
        int nextBotSpawnTick;
        List<net.minecraft.world.item.ItemStack> attackers = List.of(), defenders = List.of();
        boolean won;
        int startedAtTick = -1;
        String lastError;
        int lastErrorTick;
    }

    private record BotRespawn(String name, int due) {}

    @Override public String modeId() { return BattleModeRegistry.ASSAULT; }
    @Override public String displayName() { return "攻防模式"; }
    @Override public boolean checkVictory(MatchRoom room) { return state().won; }
    public static boolean selected() { return RoomManager.current().mode() instanceof AssaultMode; }
    public static boolean directCombat() { return selected() || TeamDeathmatch.selected(); }
    private static State state() { return RoomManager.service(State.class, State::new); }
    static boolean isCombatant(ServerPlayer player) { return state().active.contains(player.getUUID()); }

    private static List<ServerPlayer> participants(MinecraftServer server) {
        return RoomManager.players(server).stream().filter(p -> RoomManager.owns(p) && p.isAlive()
                && GameManager.current().isJoined(p.getGameProfile().getName())).toList();
    }

    public static void prompt(ServerPlayer player) {
        if (!selected() || !RoomManager.owns(player)) return;
        if (RoomManager.current().map.assaultAttackersNpcOnly) {
            player.sendSystemMessage(Component.literal("【攻防模式】纯 NPC 攻方已开启，你将加入蓝方（守方）。· 当前蓝方真人 "
                    + participants(player.server).size() + " 人。"));
            return;
        }
        var choices = state().choices;
        int red = 0, blue = 0;
        for (var p : participants(player.server)) {
            int side = choices.getOrDefault(p.getUUID(), 0);
            if (side == ATTACK) red++;
            if (side == DEFEND) blue++;
        }
        int side = choices.getOrDefault(player.getUUID(), 0);
        String status = side == 0 ? "请选择攻/守方" : "当前选择：" + sideName(side);
        player.sendSystemMessage(Component.literal("【攻防模式】" + status + " · 已选：红方 " + red + " 人，蓝方 " + blue + " 人  ")
                .append(sideButton(ATTACK, "red", ChatFormatting.RED))
                .append("  ").append(sideButton(DEFEND, "blue", ChatFormatting.BLUE)));
    }

    private static Component sideButton(int side, String arg, ChatFormatting color) {
        return Component.literal("[加入" + sideName(side) + "]").withStyle(style -> style.withColor(color)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/paimengmods br assaultside " + arg + " " + state().ballot)));
    }

    public static void forgetChoice(UUID id) { state().choices.remove(id); }

    private static String sideName(int side) { return side == ATTACK ? "红方（攻方）" : "蓝方（守方）"; }

    public static int choose(ServerPlayer player, int side, String ballot) {
        var room = RoomManager.current();
        if (!selected() || !RoomManager.owns(player) || !RoomManager.recipient(player)
                || !room.game().isJoined(player.getGameProfile().getName())
                || (room.phase() != GamePhase.WAITING && room.phase() != GamePhase.PREPARING)) {
            player.sendSystemMessage(Component.literal("【攻防模式】只能在当前攻防房间的等待或准备阶段选边。"));
            return 0;
        }
        if (room.map.assaultAttackersNpcOnly || !state().ballot.equals(ballot)) {
            if (!room.map.assaultAttackersNpcOnly) player.sendSystemMessage(Component.literal("【攻防模式】旧房间的选边按钮已失效。"));
            prompt(player);
            return 0;
        }
        var choices = state().choices;
        if (choices.getOrDefault(player.getUUID(), 0) == side) return 1;
        long occupied = participants(player.server).stream().filter(p -> !p.getUUID().equals(player.getUUID())
                && choices.getOrDefault(p.getUUID(), 0) == side).count();
        if (occupied >= room.map.getTdmTeamSize()) {
            player.sendSystemMessage(Component.literal("【攻防模式】" + sideName(side) + "已达地图的每方人数上限。"));
            prompt(player);
            return 0;
        }
        choices.put(player.getUUID(), side);
        player.sendSystemMessage(Component.literal("【攻防模式】已选择" + sideName(side) + "。"));
        for (var p : participants(player.server)) prompt(p);
        return 1;
    }

    public static Map<UUID, Integer> assignSides(MinecraftServer server) {
        var state = state();
        var players = participants(server);
        var result = state.assignments;
        result.clear();
        var map = RoomManager.current().map;
        if (map.assaultAttackersNpcOnly) {
            for (var p : players) result.put(p.getUUID(), DEFEND);
            return Map.copyOf(result);
        }
        int cap = map.getTdmTeamSize();
        int[] size = new int[3];
        Map<UUID, List<ServerPlayer>> unassigned = new LinkedHashMap<>();
        for (var p : players) {
            UUID id = p.getUUID();
            int chosen = state.choices.getOrDefault(id, 0);
            if (chosen != 0 && size[chosen] < cap) {
                result.put(id, chosen);
                size[chosen]++;
            } else {
                var party = TeamManager.INSTANCE.teamOf(id);
                UUID leader = party == null ? id : party.getLeaderId();
                unassigned.computeIfAbsent(leader, ignored -> new ArrayList<>()).add(p);
            }
        }
        var groups = new ArrayList<>(unassigned.entrySet());
        groups.sort(Comparator.<Map.Entry<UUID, List<ServerPlayer>>>comparingInt(e -> e.getValue().size()).reversed());
        for (var group : groups) {
            int preferred = result.getOrDefault(group.getKey(), 0);
            if (preferred == 0) preferred = size[ATTACK] <= size[DEFEND] ? ATTACK : DEFEND;
            int other = 3 - preferred;
            int count = group.getValue().size();
            if (size[preferred] + count > cap && size[other] + count <= cap) preferred = other;
            // 只有任一方都无法容纳整组时才拆分未选成员。
            for (var p : group.getValue()) {
                int side = size[preferred] < cap ? preferred : 3 - preferred;
                result.put(p.getUUID(), side);
                size[side]++;
            }
        }
        // 无人机时优先整队，实在缺一方才从未手选的队员中补位。
        if (map.getAssaultBotFill() == 0 && players.size() >= 2 && (size[ATTACK] == 0 || size[DEFEND] == 0)) {
            int empty = size[ATTACK] == 0 ? ATTACK : DEFEND;
            for (var p : players) {
                UUID id = p.getUUID();
                var party = TeamManager.INSTANCE.teamOf(id);
                if (!state.choices.containsKey(id) && (party == null || !party.isLeader(id))) {
                    result.put(id, empty);
                    break;
                }
            }
        }
        return Map.copyOf(result);
    }

    public static void confirmSides(MinecraftServer server) {
        for (var p : participants(server)) {
            int side = state().assignments.getOrDefault(p.getUUID(), 0);
            if (side != 0 && state().choices.getOrDefault(p.getUUID(), 0) != side) {
                p.sendSystemMessage(Component.literal("【攻防模式】本局自动分配到" + sideName(side) + "。"));
            }
        }
        MapQueue.current().clearAll();
    }

    public static String startError(MinecraftServer server) {
        var map = RoomManager.current().map;
        var area = map.assaultObjective;
        if (area == null || !area.valid()) return "请先配置据点/保护区。";
        var level = server.getLevel(RoomManager.current().dimension);
        if (level == null || area.minY() < level.getMinBuildHeight() || area.maxY() >= level.getMaxBuildHeight()
                || !TeamDeathmatch.insideMap(map, new BlockPos(area.minX(), area.minY(), area.minZ()))
                || !TeamDeathmatch.insideMap(map, new BlockPos(area.maxX(), area.maxY(), area.maxZ()))) {
            return "据点/保护区必须完整位于地图和可建造高度内。";
        }
        if (map.redSpawnPoints.isEmpty() || map.blueSpawnPoints.isEmpty()) return "请用红蓝出生点工具各标记至少一个阵营出生点。";
        if (!server.isPvpAllowed()) return "服务器未开启玩家对战，请设置 pvp=true 后重启。";
        return participants(server).isEmpty() ? "没有在线参赛者。" : null;
    }

    public static void reportStartError(MinecraftServer server, String error, boolean forced) {
        var state = state();
        var room = RoomManager.current();
        int now = room.game().getTotalTicks();
        if (!forced && error.equals(state.lastError) && now - state.lastErrorTick < 600) return;
        state.lastError = error;
        state.lastErrorTick = now;
        for (var player : RoomManager.players(server)) player.sendSystemMessage(Component.literal("【攻防模式】未开局：" + error));
        BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 房间 {} 未开局：{}", room.roomId, error);
    }

    @Override public void onMatchStart(MatchRoom room) {
        State state = state();
        state.won = false;
        state.startedAtTick = room.game().getTotalTicks();
        state.active.clear();
        state.eliminated.clear();
        state.respawns.clear();
        state.activeBots.clear();
        state.botRespawns.clear();
        state.nextBotSpawnTick = state.startedAtTick;
        state.attackers = AssaultLoadouts.resolve(room.map, true);
        state.defenders = AssaultLoadouts.resolve(room.map, false);
    }

    public static void onPhaseChanged(GameStateChangedEvent event) {
        if (!selected()) return;
        if (event.from() == GamePhase.RUNNING) {
            state().startedAtTick = -1;
            state().activeBots.clear();
            state().botRespawns.clear();
        }
        if (event.to() == GamePhase.PREPARING) {
            for (var p : participants(event.server())) prompt(p);
        }
        if (event.to() == GamePhase.WAITING || event.to() == GamePhase.RESETTING) state().assignments.clear();
    }

    public static void placeStartingPlayers(MinecraftServer server) {
        State state = state();
        state.eliminated.addAll(MatchTeamManager.current().assignedPlayerIds());
        for (var entry : TeamDeathmatch.takeInitialSpawns().entrySet()) {
            ServerPlayer player = RoomManager.player(server, entry.getKey());
            if (player == null || !RoomManager.owns(player)) continue;
            enterCombat(player, entry.getValue());
            player.sendSystemMessage(Component.literal(team(player) == ATTACK
                    ? "【攻防模式】你是红方（攻方），进入据点即可获胜。"
                    : "【攻防模式】你是蓝方（守方），阻止红方进入据点，并淘汰全部攻方。"));
        }
    }

    public static int team(LivingEntity player) {
        var team = MatchTeamManager.current().teamOf(player.getUUID());
        return team == null ? 0 : team.getTeamNumber();
    }

    private static void enterCombat(ServerPlayer player, BlockPos pos) {
        player.stopRiding();
        player.setCamera(player);
        player.teleportTo(player.serverLevel(), pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, player.getYRot(), 0);
        GameModeManager.INSTANCE.enterCombat(player);
        FullStatusReset.apply(player);
        player.setDeltaMovement(Vec3.ZERO);
        player.fallDistance = 0;
        player.getInventory().clearContent();
        AssaultLoadouts.give(player, team(player) == ATTACK ? state().attackers : state().defenders);
        state().eliminated.remove(player.getUUID());
        state().active.add(player.getUUID());
    }

    public static boolean interceptDeath(ServerPlayer player, DamageSource source) {
        if (!selected() || !RoomManager.owns(player) || team(player) == 0) return false;
        var room = RoomManager.current();
        if (room.phase() != GamePhase.RUNNING && room.phase() != GamePhase.ENDED && room.phase() != GamePhase.RESETTING) return false;
        player.setHealth(1);
        if (room.phase() == GamePhase.RUNNING && eliminate(player)) {
            recordElimination(player, source, true);
            player.stopRiding();
            player.stopUsingItem();
            MedicationManager.INSTANCE.abortAllOf(player.getUUID());
            player.removeAllEffects();
            SpeedBoostManager.remove(player);
            player.clearFire();
            player.setDeltaMovement(Vec3.ZERO);
            player.getInventory().clearContent();
            GameModeManager.INSTANCE.forceSpectatorAfterRespawn(player);
            if (team(player) == DEFEND && room.map.defenderRespawn) {
                int delay = room.map.assaultRespawnDelay;
                state().respawns.put(player.getUUID(), room.game().getTotalTicks() + delay * GameRules.TICKS_PER_SECOND);
                player.displayClientMessage(Component.literal(delay + " 秒后返回守方出生点"), true);
            }
        }
        return true;
    }

    public static void onBotSpawn(BattleRoyaleBot bot, BlockPos pos) {
        var room = RoomManager.current();
        var team = MatchTeamManager.current().teamOf(bot.getUUID());
        var member = team.member(bot.getUUID());
        boolean red = team.getTeamNumber() == ATTACK;
        var routes = room.map.assaultRoutes;
        var route = red && !routes.isEmpty()
                ? routes.get(Math.floorMod(member.squadIndex() - 1, routes.size())) : null;
        bot.setAssaultHome(pos, route, routes.size() == 1);
        bot.equipGun(red ? state().attackers : state().defenders);
        bot.setCustomName(Component.literal((red ? "[红方 " : "[蓝方 ") + member.squadIndex() + "号] " + member.name())
                .withStyle(red ? ChatFormatting.RED : ChatFormatting.BLUE));
        state().activeBots.put(bot.getUUID(), bot);
    }

    public static boolean interceptBotDeath(BattleRoyaleBot bot, DamageSource source, ServerLevel level) {
        var room = RoomManager.current();
        if (!selected() || level.dimension() != room.dimension) return false;
        if (room.phase() == GamePhase.RUNNING && state().activeBots.remove(bot.getUUID(), bot)) {
            recordElimination(bot, source, true);
            if (team(bot) == DEFEND && room.map.defenderRespawn) {
                String name = MatchTeamManager.current().teamOf(bot.getUUID()).member(bot.getUUID()).name();
                state().botRespawns.put(bot.getUUID(), new BotRespawn(name,
                        room.game().getTotalTicks() + room.map.assaultRespawnDelay * GameRules.TICKS_PER_SECOND));
            }
        }
        BotManager.current().release(level, bot.getUUID());
        bot.discard();
        return true;
    }

    private static void recordElimination(LivingEntity victim, DamageSource source, boolean announce) {
        var server = victim.getServer();
        var killer = KillFeed.resolveKiller(victim, source);
        boolean enemy = killer != null && killer.level() == victim.level() && team(killer) != 0
                && team(killer) != team(victim) && isActiveUnit(killer);
        MatchTeamManager.current().trackAssaultElimination(victim.getUUID(), true, server);
        StatsManager.current().onEliminated(victim, enemy ? source : null);
        if (announce) KillFeed.current().announceAssaultElimination(victim, enemy ? killer : null, source);
        if (enemy) AssaultEliminationSound.play(victim);
    }

    private static boolean isActiveUnit(LivingEntity entity) {
        if (entity instanceof ServerPlayer player) return RoomManager.owns(player) && isCombatant(player);
        return entity instanceof BattleRoyaleBot bot && state().activeBots.get(bot.getUUID()) == bot;
    }

    public static boolean isEnemy(LivingEntity unit, LivingEntity other) {
        return unit.level() == other.level() && isActiveUnit(other) && team(other) != 0 && team(unit) != team(other);
    }

    private static void restored(UUID id, MinecraftServer server) {
        MatchTeamManager.current().trackAssaultElimination(id, false, server);
        StatsManager.current().assaultRespawn(id, server);
    }

    private static boolean eliminate(ServerPlayer player) {
        if (!state().active.remove(player.getUUID())) return false;
        state().eliminated.add(player.getUUID());
        return true;
    }

    public static void onDeparture(ServerPlayer player, boolean disconnected) {
        if (!selected() || RoomManager.current().phase() != GamePhase.RUNNING) return;
        if (!disconnected) state().respawns.remove(player.getUUID());
        if (eliminate(player)) recordElimination(player, null, false);
    }

    public static boolean isWaitingAsSpectator(ServerPlayer player) {
        return selected() && RoomManager.current().phase() == GamePhase.RUNNING
                && state().eliminated.contains(player.getUUID());
    }

    public static boolean blocksDamage(ServerPlayer victim, DamageSource source) {
        if (!selected() || RoomManager.current().phase() != GamePhase.RUNNING || !RoomManager.owns(victim)) return false;
        if (state().eliminated.contains(victim.getUUID())) return true;
        return blocksParticipantDamage(victim, source);
    }

    public static boolean blocksParticipantDamage(LivingEntity victim, DamageSource source) {
        var attacker = KillFeed.resolveKiller(victim, source);
        return attacker != null && (!isActiveUnit(attacker) || attacker.level() != victim.level()
                || (team(victim) != 0 && team(victim) == team(attacker)));
    }

    public static void tick(MinecraftServer server) {
        MatchRoom room = RoomManager.current();
        State state = state();
        var level = server.getLevel(room.dimension);
        if (level == null) return;
        int now = room.game().getTotalTicks();
        boolean spawnCycle = now >= state.nextBotSpawnTick;
        if (spawnCycle) {
            state.nextBotSpawnTick = now + GameRules.TICKS_PER_SECOND;
            BotManager.current().tickAssaultSpawns(level);
        }
        var bounds = room.map.assaultObjective.bounds();
        for (var bot : state.activeBots.values()) {
            if (isLivingAttacker(bot, level) && bounds.contains(bot.position())) {
                finish(server, ATTACK);
                return;
            }
        }
        for (UUID id : state.active) {
            ServerPlayer player = RoomManager.player(server, id);
            if (isLivingAttacker(player) && bounds.contains(player.position())) {
                finish(server, ATTACK);
                return;
            }
        }
        if (checkAttackers(server, level)) return;
        if (spawnCycle) {
            for (var it = state.botRespawns.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                if (now < entry.getValue().due()) continue;
                if (BotManager.current().respawnAssaultDefender(level, entry.getKey(), entry.getValue().name()) != null) {
                    restored(entry.getKey(), server);
                    it.remove();
                }
            }
        }
        for (var it = state.respawns.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (entry.getValue() > room.game().getTotalTicks()) continue;
            ServerPlayer player = RoomManager.player(server, entry.getKey());
            if (player == null || !RoomManager.owns(player) || team(player) != DEFEND) continue;
            BlockPos pos = TeamDeathmatch.teamSpawn(player, DEFEND);
            if (pos == null) {
                entry.setValue(room.game().getTotalTicks() + GameRules.TICKS_PER_SECOND);
                player.displayClientMessage(Component.literal("守方出生点被占用或堵塞，稍后重试"), true);
                continue;
            }
            it.remove();
            enterCombat(player, pos);
            restored(player.getUUID(), server);
        }
    }

    private static boolean isLivingAttacker(ServerPlayer player) {
        return player != null && RoomManager.owns(player) && player.isAlive() && !player.isSpectator() && team(player) == ATTACK;
    }

    private static boolean isLivingAttacker(BattleRoyaleBot bot, ServerLevel level) {
        return bot.level() == level && bot.isAlive() && !bot.isRemoved() && team(bot) == ATTACK;
    }

    private static boolean checkAttackers(MinecraftServer server, ServerLevel level) {
        for (UUID id : state().active) if (isLivingAttacker(RoomManager.player(server, id))) return false;
        for (var bot : state().activeBots.values()) if (isLivingAttacker(bot, level)) return false;
        var manager = MatchTeamManager.current();
        for (var team : manager.teams()) {
            if (team.getTeamNumber() == ATTACK && manager.reservedBotsFor(team) > 0) return false;
        }
        finish(server, DEFEND);
        return true;
    }

    private static void finish(MinecraftServer server, int winningTeam) {
        var room = RoomManager.current();
        var state = state();
        if (room.phase() != GamePhase.RUNNING || state.won) return;
        state.won = true;
        int seconds = (room.game().getTotalTicks() - state.startedAtTick) / GameRules.TICKS_PER_SECOND;
        if (winningTeam == DEFEND) {
            BattleRoyaleMod.LOGGER.info("[BR-ASSAULT] 房间 {}：守方获胜，耗时 {} 秒", room.roomId, seconds);
        }
        Component win = Component.translatable("message.battleroyale.assault.win", seconds);
        Component lose = Component.translatable("message.battleroyale.assault.lose");
        // 参赛名单包含已淘汰的队员；逐个核对在线位置和房间归属。
        for (UUID id : MatchTeamManager.current().assignedPlayerIds()) {
            ServerPlayer player = RoomManager.player(server, id);
            if (player == null || !RoomManager.owns(player)) continue;
            int playerTeam = team(player);
            if (playerTeam != ATTACK && playerTeam != DEFEND) continue;
            Component message = playerTeam == winningTeam ? win : lose;
            player.connection.send(new ClientboundSetTitleTextPacket(message));
            player.sendSystemMessage(message);
        }
        GameManager.current().requestStop(server);
    }
}
