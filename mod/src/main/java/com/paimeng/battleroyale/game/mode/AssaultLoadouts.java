package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.LootPoolParser;
import com.paimeng.battleroyale.map.GameMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

final class AssaultLoadouts {
    private static final int SLOTS = 36;

    static List<ItemStack> resolve(GameMap map, boolean attacker) {
        String role = attacker ? "攻方" : "守方";
        try {
            String text = attacker ? map.assaultAttackerLoadout : map.assaultDefenderLoadout;
            var groups = LootPoolParser.parseStrict(text, "BR-ASSAULT", map.mapId);
            if (groups.isEmpty()) throw new IllegalArgumentException("配装为空或语法无效");
            var items = new ArrayList<ItemStack>();
            boolean tacz = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("tacz");
            for (var group : groups) for (var item : group) {
                ItemStack stack = tacz && TaczTerminalGuns.isGun(item) ? TaczTerminalGuns.build(item) : item;
                if (stack.isEmpty()) throw new IllegalArgumentException("物品为空或枪械不存在");
                int limit = Math.max(1, stack.getMaxStackSize());
                if (stack.getCount() > (SLOTS - items.size()) * limit) {
                    throw new IllegalArgumentException("配装超出 36 格背包容量");
                }
                for (int left = stack.getCount(); left > 0; left -= limit) {
                    var part = stack.copy();
                    part.setCount(Math.min(left, limit));
                    items.add(part);
                }
            }
            return List.copyOf(items);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 地图 {} {}使用默认配装：{}", map.mapId, role, e.toString());
            return List.of(new ItemStack(Items.IRON_SWORD), new ItemStack(Items.CHAINMAIL_CHESTPLATE),
                    new ItemStack(Items.BREAD, 4));
        }
    }

    static void give(ServerPlayer player, List<ItemStack> items) {
        var inventory = player.getInventory();
        for (int i = 0; i < items.size(); i++) inventory.setItem(i, items.get(i).copy());
        inventory.setChanged();
        player.inventoryMenu.broadcastChanges();
    }

    private AssaultLoadouts() {}
}
