package com.paimeng.battleroyale.game.mode;

import com.google.gson.*;
import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.map.GameMap;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class ModepackManager {
    private static final String KILLS = "killTarget", DELAY = "respawnDelaySeconds";
    private static volatile Map<String, Pack> packs = Map.of();
    public record Pack(String id, String name, GameModeHandler handler, Map<String, JsonElement> defaults, Set<String> allowed) {}
    private ModepackManager() {}
    public static Pack get(String id) { return id == null ? null : packs.get(id); }
    public static Collection<Pack> all() { return packs.values(); }

    public static void load() {
        Path root = FabricLoader.getInstance().getConfigDir().resolve("battleroyale/modepacks");
        Map<String, Pack> next = new LinkedHashMap<>();
        try {
            Files.createDirectories(root);
            try (var entries = Files.list(root)) {
                for (Path dir : entries.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                    try {
                        var pack = read(dir);
                        if (next.size() + BattleModeRegistry.registeredModes().size() >= BattleModeRegistry.MAX_MODES)
                            throw new IllegalArgumentException("玩法列表已满");
                        if (BattleModeRegistry.direct(pack.id()) != null || next.putIfAbsent(pack.id(), pack) != null)
                            throw new IllegalArgumentException("玩法 ID 已存在：" + pack.id());
                    } catch (IOException | RuntimeException e) {
                        BattleRoyaleMod.LOGGER.warn("[BR-MODEPACK] 跳过 {}：{}", dir.getFileName(), e.toString());
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            BattleRoyaleMod.LOGGER.warn("[BR-MODEPACK] 无法扫描模式包：{}", e.toString());
        }
        packs = Collections.unmodifiableMap(next);
        BattleRoyaleMod.LOGGER.info("[BR-MODEPACK] 已载入 {} 个模式包", packs.size());
    }

    private static Pack read(Path dir) throws IOException {
        Path file = dir.resolve("modepack.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 32768)
            throw new IllegalArgumentException("缺少 modepack.json 或配置超过 32 KiB");
        JsonObject json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        if (integer(json.get("apiVersion"), 1) != 1) throw new IllegalArgumentException("不支持该 API 版本");
        String packId = text(json, "packId");
        if (!packId.matches("[a-z0-9_.-]{1,48}") || !packId.equals(dir.getFileName().toString()))
            throw new IllegalArgumentException("packId 格式非法或与目录名不同");
        String name = text(json, "displayName");
        if (name.isBlank() || name.length() > BattleModeRegistry.MAX_NAME_LENGTH) throw new IllegalArgumentException("无效的显示名");
        String ref = text(json, "handler");
        String id = text(json, "modeId");
        String base = switch (ref) {
            case "builtin:classic", "builtin:frozen", "builtin:tdm" -> ref.substring(8);
            default -> {
                if (!BattleModeRegistry.externalId(ref)) throw new IllegalArgumentException("无效的处理器 ID");
                yield ref;
            }
        };
        var handler = BattleModeRegistry.direct(base);
        if (handler == null) throw new IllegalArgumentException("处理器未注册：" + ref);
        // 兼容最小示例：modeId=tdm 表示复用内置玩法，实际存图使用命名空间 ID。
        if (id.equals(base) && ref.startsWith("builtin:")) id = "modepack:" + packId;
        if (!BattleModeRegistry.externalId(id)) throw new IllegalArgumentException("外部玩法 ID 必须带命名空间且不能覆盖内置模式");
        Map<String, JsonElement> defaults = new LinkedHashMap<>();
        Set<String> allowed = new LinkedHashSet<>();
        if (json.has("defaultParams")) for (var entry : json.getAsJsonObject("defaultParams").entrySet()) {
            validateKey(entry.getKey());
            if (!valid(handler, entry.getKey(), entry.getValue())) throw new IllegalArgumentException("无效参数：" + entry.getKey());
            defaults.put(entry.getKey(), entry.getValue());
        }
        if (json.has("allowedOverrides")) for (var entry : json.getAsJsonArray("allowedOverrides")) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("覆盖字段必须是字符串");
            String key = entry.getAsString();
            validateKey(key);
            if (!defaults.containsKey(key)) throw new IllegalArgumentException("可覆盖参数没有默认值：" + key);
            allowed.add(key);
        }
        return new Pack(id, name, handler, Map.copyOf(defaults), Set.copyOf(allowed));
    }

    private static void validateKey(String key) {
        if (!key.matches("[a-zA-Z0-9_.-]{1,64}")) throw new IllegalArgumentException("无效参数名：" + key);
    }
    private static String text(JsonObject json, String key) {
        JsonElement value = json.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("缺少字符串字段：" + key);
        return value.getAsString();
    }
    private static int integer(JsonElement value, int max) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.getAsString().matches("[0-9]{1,9}")) return -1;
        int number = value.getAsInt();
        return number >= 1 && number <= max ? number : -1;
    }
    private static boolean valid(GameModeHandler handler, String key, JsonElement value) {
        if (!(handler instanceof TeamDeathmatch)) return value != null && !value.isJsonNull();
        return switch (key) {
            case KILLS -> integer(value, GameMap.MAX_TDM_KILL_TARGET) > 0;
            case DELAY -> integer(value, GameMap.MAX_TDM_RESPAWN_DELAY) > 0;
            default -> false;
        };
    }
    public static void applyToRoom(GameMap map) {
        Pack pack = get(map.effectiveModeId());
        if (pack == null) return;
        map.enableFrozenMode = pack.handler().modeId().equals(BattleModeRegistry.FROZEN);
        var resolved = new JsonObject();
        pack.defaults().forEach((key, value) -> resolved.add(key, value.deepCopy()));
        if (map.modeParams != null) for (var entry : map.modeParams.entrySet()) {
            if (pack.allowed().contains(entry.getKey()) && valid(pack.handler(), entry.getKey(), entry.getValue()))
                resolved.add(entry.getKey(), entry.getValue().deepCopy());
        }
        map.modeParams = resolved;
        if (pack.handler() instanceof TeamDeathmatch) {
            map.tdmKillTarget = resolved.has(KILLS) ? resolved.get(KILLS).getAsInt() : GameMap.DEFAULT_TDM_KILL_TARGET;
            map.tdmRespawnDelay = resolved.has(DELAY) ? resolved.get(DELAY).getAsInt() : GameMap.DEFAULT_TDM_RESPAWN_DELAY;
        }
    }
}
