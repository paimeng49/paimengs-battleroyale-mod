package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.match.MatchRoom;
import com.paimeng.battleroyale.team.MatchTeamManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 模组可在初始化时注册模式；模式 ID 唯一，不能覆盖内置模式。 */
public final class BattleModeRegistry {
    public static final String CLASSIC = "classic";
    public static final String FROZEN = "frozen";
    public static final String TDM = "tdm";
    public static final String ASSAULT = "assault";
    public static final int MAX_ID_LENGTH = 64;
    public static final int MAX_NAME_LENGTH = 128;
    public static final int MAX_MODES = 128;

    private static final Map<String, GameModeHandler> MODES = new LinkedHashMap<>();
    static {
        MODES.put(CLASSIC, new BuiltIn(CLASSIC, "经典模式", true));
        MODES.put(FROZEN, new BuiltIn(FROZEN, "极寒模式", true));
        MODES.put(TDM, new TeamDeathmatch());
        MODES.put(ASSAULT, new AssaultMode());
    }

    private BattleModeRegistry() {}

    public static synchronized void register(GameModeHandler handler) {
        String id = handler.modeId();
        String name = handler.displayName();
        if (id == null || !externalId(id) || name == null || name.isBlank()
                || name.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("无效的玩法 ID 或名称: " + id);
        }
        if (MODES.containsKey(id)) throw new IllegalArgumentException("玩法 ID 已注册: " + id);
        if (MODES.size() >= MAX_MODES) throw new IllegalStateException("注册的玩法数量已达上限");
        MODES.put(id, handler);
    }

    public static boolean externalId(String id) {
        return id != null && id.length() <= MAX_ID_LENGTH && !id.startsWith("builtin:")
                && id.matches("[a-z0-9_.-]+:[a-z0-9_./-]+");
    }

    static synchronized GameModeHandler direct(String id) { return MODES.get(id); }
    public static GameModeHandler find(String id) {
        GameModeHandler direct = direct(id);
        var pack = ModepackManager.get(id);
        return direct != null ? direct : pack == null ? null : pack.handler();
    }

    public static synchronized List<GameModeHandler> registeredModes() { return List.copyOf(MODES.values()); }

    private static boolean providersLoaded;

    public static synchronized void loadProviders() {
        if (providersLoaded) return;
        providersLoaded = true;
        var loader = net.fabricmc.loader.api.FabricLoader.getInstance();
        for (var entry : loader.getEntrypointContainers("battleroyale:mode_provider", BattleModeProvider.class)) {
            try { register(entry.getEntrypoint().handler()); }
            catch (RuntimeException | LinkageError e) {
                com.paimeng.battleroyale.BattleRoyaleMod.LOGGER.warn("[BR-MODEPACK] 扩展 {} 注册失败：{}",
                        entry.getProvider().getMetadata().getId(), e.toString());
            }
        }
    }

    private record BuiltIn(String modeId, String displayName, boolean playable) implements GameModeHandler {
        @Override public boolean checkVictory(MatchRoom room) {
            return playable && MatchTeamManager.current().isMatchDecided();
        }
    }
}
