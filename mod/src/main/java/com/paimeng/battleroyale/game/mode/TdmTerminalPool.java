package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.LootPoolParser;
import com.paimeng.battleroyale.map.GameMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import java.util.*;

public final class TdmTerminalPool {
    private static final String BASE = "minecraft:iron_sword || minecraft:chainmail_chestplate |and| minecraft:chainmail_leggings || minecraft:iron_chestplate || battleroyale:bandage 3 |and| battleroyale:first_aid_kit";
    private static final String[] GUNS = {"glock_17", "ak47", "m4a1"};
    public record Pool(List<List<ItemStack>> groups, boolean fallback) {}

    public static Pool resolve(GameMap map) {
        String text = LootPoolParser.cleanConfiguration(map.tdmTerminalPool);
        if (!text.isEmpty()) {
            var groups = LootPoolParser.parseTerminal(text, map.mapId);
            try {
                if (!groups.isEmpty() && groups.size() <= 128) {
                    List<List<ItemStack>> ready = new ArrayList<>();
                    for (var group : groups) {
                        var built = build(group);
                        if (built.isEmpty()) throw new IllegalArgumentException("空组、枪械未加载或数量超出限制");
                        ready.add(built);
                    }
                    return new Pool(ready, false);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                BattleRoyaleMod.LOGGER.warn("[BR-TDM-TERMINAL] 地图 {} 自定义枪械或物资组无效：{}", map.mapId, e.toString());
            }
            BattleRoyaleMod.LOGGER.warn("[BR-TDM-TERMINAL] 地图 {} 终端池无效，使用默认池", map.mapId);
        }
        var defaults = new ArrayList<>(LootPoolParser.parseTerminal(BASE, map.mapId));
        if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("tacz")) for (String gun : GUNS) {
            try {
                var configured = LootPoolParser.parseTerminal("tacz:modern_kinetic_gun{GunId:\"tacz:" + gun + "\"}", map.mapId);
                if (!configured.isEmpty()) {
                    var items = build(configured.get(0));
                    if (!items.isEmpty()) defaults.add(items);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                BattleRoyaleMod.LOGGER.warn("[BR-TDM-TERMINAL] 默认枪械 {} 不可用：{}", gun, e.toString());
            }
        }
        return new Pool(defaults, true);
    }

    private static List<ItemStack> build(List<ItemStack> input) throws ReflectiveOperationException {
        if (input.size() > 36) return List.of();
        List<ItemStack> result = new ArrayList<>();
        int slots = 0;
        for (var stack : input) {
            var id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            if (id.getNamespace().equals("tacz")) {
                if (id.getPath().equals("ammo") || id.getPath().equals("ammo_box")) continue;
                if (TaczTerminalGuns.isGun(stack)) stack = TaczTerminalGuns.build(stack);
            }
            if (stack.isEmpty() || stack.getCount() > 2304) return List.of();
            int limit = Math.max(1, stack.getMaxStackSize());
            for (int left = stack.getCount(); left > 0; left -= limit) {
                if (++slots > 36) return List.of();
                var part = stack.copy();
                part.setCount(Math.min(left, limit));
                result.add(part);
            }
        }
        return result;
    }
}
