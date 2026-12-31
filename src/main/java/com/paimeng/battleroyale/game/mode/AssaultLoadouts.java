package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.LootPoolParser;
import com.paimeng.battleroyale.map.GameMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

final class AssaultLoadouts {
    private static final int SLOTS = 36;
    private static final Set<String> FIRE_MODES = Set.of("AUTO", "SEMI", "BURST");

    static List<ItemStack> resolve(GameMap map, boolean attacker) {
        String role = attacker ? "攻方" : "守方";
        String text = attacker ? map.assaultAttackerLoadout : map.assaultDefenderLoadout;
        var groups = LootPoolParser.parseFixedLoadout(text, "BR-ASSAULT " + role, map.mapId);
        var items = new ArrayList<ItemStack>();
        for (var group : groups) {
            var parts = new ArrayList<ItemStack>();
            try {
                for (var item : group) {
                    ItemStack stack = prepareTaczItem(item, map.mapId, role);
                    int limit = Math.max(1, stack.getMaxStackSize());
                    if (stack.getCount() > (long) (SLOTS - items.size() - parts.size()) * limit) {
                        throw new IllegalArgumentException("配装超出 36 格背包容量");
                    }
                    for (int left = stack.getCount(); left > 0; left -= limit) {
                        var part = stack.copy();
                        part.setCount(Math.min(left, limit));
                        parts.add(part);
                    }
                }
                items.addAll(parts);
            } catch (RuntimeException | LinkageError e) {
                BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 地图 {} {}跳过配装组：{}", map.mapId, role, e.toString());
            }
        }
        if (!items.isEmpty()) return List.copyOf(items);
        BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 地图 {} {}没有可用的配装组，使用默认配装", map.mapId, role);
        return List.of(new ItemStack(Items.IRON_SWORD), new ItemStack(Items.CHAINMAIL_CHESTPLATE),
                new ItemStack(Items.BREAD, 4));
    }

    private static ItemStack prepareTaczItem(ItemStack stack, String mapId, String role) {
        String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        boolean gun = itemId.equals("tacz:modern_kinetic_gun");
        if (!gun && !itemId.equals("tacz:ammo")) return stack;
        var tag = stack.getTag();
        String key = gun ? "GunId" : "AmmoId";
        String rawId = tag == null ? "" : tag.getString(key);
        ResourceLocation id = rawId.indexOf(':') > 0 && !rawId.endsWith(":") ? ResourceLocation.tryParse(rawId) : null;
        if (id == null) throw new IllegalArgumentException(itemId + " 的 " + key + " 不合法：" + rawId);
        if (gun && !FIRE_MODES.contains(tag.getString("GunFireMode"))) {
            throw new IllegalArgumentException(id + " 的 GunFireMode 必须是 AUTO、SEMI 或 BURST");
        }
        try {
            Class<?> api = Class.forName("com.tacz.guns.api.TimelessAPI");
            var index = (Optional<?>) api.getMethod(gun ? "getCommonGunIndex" : "getCommonAmmoIndex", ResourceLocation.class)
                    .invoke(null, id);
            if (index.isEmpty()) throw new IllegalArgumentException(key + " 不在已加载的枪包中：" + id);
            if (gun) {
                // 兼容时沿用原先的装填；枪包或移植版不支持构造接口时，直接保留原本已解析的 NBT。
                ItemStack built = TaczTerminalGuns.build(stack);
                if (!built.isEmpty() && built.hasTag()) {
                    built.setTag(built.getTag().copy().merge(tag));
                    return built;
                }
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 地图 {} {}无法调用 TaCZ 接口，使用 {} 的原配装数据：{}",
                    mapId, role, id, e.toString());
        }
        return stack;
    }

    static void give(ServerPlayer player, List<ItemStack> items) {
        var inventory = player.getInventory();
        for (int i = 0; i < items.size(); i++) inventory.setItem(i, items.get(i).copy());
        inventory.setChanged();
        player.inventoryMenu.broadcastChanges();
    }

    private AssaultLoadouts() {}
}
