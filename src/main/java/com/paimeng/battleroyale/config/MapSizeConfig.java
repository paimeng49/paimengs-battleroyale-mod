package com.paimeng.battleroyale.config;

import com.google.gson.JsonParser;
import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.loader.api.FabricLoader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

/** 仅校验新选区，不阻止已有地图加载。 */
public final class MapSizeConfig {
    private static final int DEFAULT_SIZE = 8192;
    private static int maxMapSize = DEFAULT_SIZE;

    private MapSizeConfig() {}

    public static int maxMapSize() {
        return maxMapSize;
    }

    public static boolean exceedsLimit(int x1, int x2, int z1, int z2) {
        return maxMapSize != -1 && (Math.abs((long) x2 - x1) > maxMapSize || Math.abs((long) z2 - z1) > maxMapSize);
    }

    public static void loadOrCreate() {
        var path = FabricLoader.getInstance().getConfigDir().resolve("battleroyale/map_size.json");
        maxMapSize = DEFAULT_SIZE;
        try {
            if (Files.notExists(path)) {
                Files.createDirectories(path.getParent());
                Files.writeString(path, "{\n  \"maxMapSize\": " + DEFAULT_SIZE + "\n}\n", StandardOpenOption.CREATE_NEW);
                return;
            }
            var value = JsonParser.parseString(Files.readString(path)).getAsJsonObject().get("maxMapSize");
            if (value == null) return;
            int size = Integer.parseInt(value.getAsString());
            if (size == -1) return;
            if (size <= 0) throw new IllegalArgumentException("maxMapSize 必须为正整数或 -1");
            maxMapSize = size;
        } catch (IOException | RuntimeException ex) {
            BattleRoyaleMod.LOGGER.warn("读取地图跨度配置 {} 失败，使用默认值 {}：{}", path, DEFAULT_SIZE, ex.toString());
        }
    }
}
