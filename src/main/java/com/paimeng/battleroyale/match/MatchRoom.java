package com.paimeng.battleroyale.match;

import com.paimeng.battleroyale.command.CommandRoots;
import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.game.mode.BattleModeRegistry;
import com.paimeng.battleroyale.game.mode.GameModeHandler;
import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.zone.*;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import java.util.*;
import java.util.function.Supplier;

/** 只在服务器主线程推进。创建中仅持有预订，不提前写入比赛名单。 */
public final class MatchRoom {
    public final String roomId, mapId;
    public final int roomIndex;
    public final ResourceKey<Level> dimension;
    public final GameMap map;
    private final GameModeHandler mode;
    public GameModeHandler mode() { return mode; }
    public enum State { COPYING, LOADING, READY, RESETTING, FAILED }
    public State state = State.COPYING;
    public int repairPlaceholderChunks;
    final Set<UUID> reservation = new LinkedHashSet<>();
    final Set<UUID> members = new LinkedHashSet<>();
    int loadingTicks;
    public int idleKeepaliveTicks, activeSyncTicks, throttle, tickCounter;
    public boolean wasSending;
    public long sentPackets, sentEntries;
    // 管理器随房间一起释放；保留各管理器私有构造方法。
    private final Map<Class<?>,Object> services = new HashMap<>();
    <T> T service(Class<T> type, Supplier<T> factory) {
        return type.cast(services.computeIfAbsent(type, ignored -> factory.get()));
    }
    MatchRoom(GameMap map, int index) {
        this.map = map;
        this.mode = BattleModeRegistry.find(map == null ? BattleModeRegistry.CLASSIC : map.effectiveModeId());
        if (map != null) com.paimeng.battleroyale.game.mode.ModepackManager.applyToRoom(map);
        mapId = map == null ? "" : map.mapId;
        roomIndex = index;
        dimension = map == null ? null : GameWorldManager.roomDimension(mapId, index);
        roomId = map == null ? "lobby" : dimension.location().getPath();
    }
    public GameManager game() { return service(GameManager.class, GameManager::new); }
    public GamePhase phase() { return game().getPhase(); }
    public boolean isParticipant(net.minecraft.server.level.ServerPlayer player) {
        return members.contains(player.getUUID()) && game().isJoined(player.getGameProfile().getName());
    }
    private PrepareBallot prepareBallot;
    private static final String VOTE_KEY = "message.battleroyale.voteskip.";

    private boolean validVoter(ServerPlayer player) {
        return player != null && player.level().dimension().equals(dimension) && isParticipant(player)
                && player.isAlive() && !player.isSpectator()
                && !MatchTeamManager.current().wasEliminatedThisMatch(player.getUUID());
    }

    private List<ServerPlayer> voters(MinecraftServer server) {
        return members.stream().map(server.getPlayerList()::getPlayer).filter(this::validVoter).toList();
    }

    private static Component voteText(String suffix, Object... args) {
        return Component.translatable(VOTE_KEY + suffix, args);
    }

    private Component voteButtons() {
        String root = CommandRoots.BR_PREFIX + " voteskip ";
        return voteText("choose").copy().append(" ")
                .append(voteButton("yes", root + "yes " + prepareBallot.token, ChatFormatting.GREEN)).append(" ")
                .append(voteButton("no", root + "no " + prepareBallot.token, ChatFormatting.RED));
    }

    private static Component voteButton(String label, String command, ChatFormatting color) {
        return Component.literal("[").append(voteText(label)).append("]")
                .withStyle(style -> style.withColor(color).withUnderlined(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command)));
    }

    public int startPrepareVote(ServerPlayer player) {
        if (state != State.READY || phase() != GamePhase.PREPARING || !validVoter(player)) {
            player.sendSystemMessage(voteText("not_eligible"));
            return 0;
        }
        if (!WarmupManager.current().canSkipPreparation() || (prepareBallot != null && !prepareBallot.isOpen())) {
            player.sendSystemMessage(voteText("closed"));
            return 0;
        }
        if (prepareBallot != null) {
            player.sendSystemMessage(voteButtons());
            return 1;
        }
        prepareBallot = new PrepareBallot();
        var announcement = voteText("started", player.getDisplayName()).copy().append(" ").append(voteButtons());
        voters(player.server).forEach(p -> p.sendSystemMessage(announcement));
        return 1;
    }

    public int castPrepareVote(ServerPlayer player, String token, boolean yes) {
        if (state != State.READY || phase() != GamePhase.PREPARING || !validVoter(player)) {
            player.sendSystemMessage(voteText("not_eligible"));
            return 0;
        }
        if (prepareBallot == null || !prepareBallot.isOpen() || !prepareBallot.token.equals(token)
                || !WarmupManager.current().canSkipPreparation()) {
            player.sendSystemMessage(voteText("closed"));
            return 0;
        }
        if (!prepareBallot.cast(player.getUUID(), yes)) {
            player.sendSystemMessage(voteText("duplicate"));
            return 0;
        }
        evaluatePrepareVote(player.server, true);
        return 1;
    }

    void sendPrepareVote(ServerPlayer player) {
        if (prepareBallot != null && prepareBallot.isOpen() && validVoter(player)) player.sendSystemMessage(voteButtons());
    }

    void evaluatePrepareVote(MinecraftServer server, boolean announceTally) {
        if (prepareBallot == null || !prepareBallot.isOpen() || state != State.READY || phase() != GamePhase.PREPARING) return;
        if (!WarmupManager.current().canSkipPreparation()) {
            closePrepareVote(server);
            return;
        }
        var voters = voters(server);
        var eligible = new HashSet<UUID>();
        voters.forEach(p -> eligible.add(p.getUUID()));
        var tally = prepareBallot.tally(eligible);
        switch (tally.result()) {
            case ACCEPTED -> {
                prepareBallot.close(); // 先关闭，推进阶段时就不会再发取消提示。
                boolean skipped = WarmupManager.current().skipPreparationByVote(server);
                voters.forEach(p -> p.sendSystemMessage(voteText(skipped ? "passed" : "start_failed")));
            }
            case REJECTED -> {
                prepareBallot.close();
                voters.forEach(p -> p.sendSystemMessage(voteText("rejected")));
            }
            case PENDING -> {
                if (announceTally) voters.forEach(p -> p.sendSystemMessage(voteText("tally", tally.yes(), tally.no(), tally.eligible())));
            }
        }
    }

    public void closePrepareVote(MinecraftServer server) {
        if (prepareBallot == null || !prepareBallot.isOpen()) return;
        prepareBallot.close();
        if (server != null) voters(server).forEach(p -> p.sendSystemMessage(voteText("cancelled")));
    }

    public void onPreparePhaseEnded(MinecraftServer server) {
        closePrepareVote(server);
        prepareBallot = null;
    }

    public boolean canJoin() {
        return state == State.READY && phase().allowsRosterChange();
    }
    public boolean hasSpace(int size) {
        return size > 0 && size <= map.getMaxPlayers() - game().getPlayerCount();
    }
    public boolean accepts(int size) {
        return canJoin() && hasSpace(size);
    }
    public String summary() {
        return roomId+"  地图 "+mapId+" #"+roomIndex+"  "+switch(state) {
            case COPYING -> "复制中或排队中";
            case LOADING -> "加载中";
            case RESETTING -> "重置中";
            case FAILED -> "重置失败";
            case READY -> phase().name();
        }+"  "+game().getPlayerCount()+"/"+map.getMaxPlayers()
                +(repairPlaceholderChunks > 0 ? "  含 "+repairPlaceholderChunks+" 个修复占位区块" : "");
    }
}
