package com.paimeng.battleroyale.match;

import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.game.mode.BattleModeRegistry;
import com.paimeng.battleroyale.game.mode.GameModeHandler;
import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.zone.*;
import net.minecraft.resources.ResourceKey;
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
    public boolean accepts(int size) {
        return state == State.READY && phase() == GamePhase.WAITING && game().getPlayerCount()+size <= map.getMaxPlayers();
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
