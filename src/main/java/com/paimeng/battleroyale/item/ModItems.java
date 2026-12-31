package com.paimeng.battleroyale.item;

import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;

/** 模组物品注册表。 */
public final class ModItems {
    public static final Item SELF_REVIVER = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "self_reviver"),
            new SelfReviverItem(new Item.Properties().stacksTo(1)));

    public static final Item SELECTION_TOOL = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "selection_tool"),
            new SelectionToolItem(new Item.Properties().stacksTo(1)));

    /** 旧的区域地标工具：右键在 GameMap.lootPoints 里添加带名字的地图标签。 */
    public static final Item LOOT_TOOL = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "loot_tool"),
            new LootToolItem(new Item.Properties().stacksTo(1)));

    /** 物资箱生成工具：右键在 GameMap.manualLootSpawns 里记录开局强制出箱子的坐标。 */
    public static final Item CHEST_SPAWN_TOOL = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "chest_spawn_tool"),
            new ChestSpawnToolItem(new Item.Properties().stacksTo(1)));

    public static final Item SPAWN_TOOL = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "spawn_tool"),
            new SpawnToolItem(new Item.Properties().stacksTo(1)));

    // ------------------------------------------------------------------
    // [r149 MEDICAL 模块二][r241 重做] 五种医疗物品：右键点击触发打药状态机，秒数 / 效果 / 限制见 MedicalItem。
    // 贴图与模型走 assets/battleroyale/{models,item,textures/item}/<id>。
    // ------------------------------------------------------------------

    /** 绷带：点击右键打药 2 秒，瞬间回 5 点血；血量 >= 15 无法使用；堆叠 10。 */
    public static final Item BANDAGE = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "bandage"),
            new MedicalItem(new Item.Properties().stacksTo(10),
                    MedicalItem.Strategy.INSTANT_HEAL_5, 2, 0, 0, 0.0, 0));

    /** 急救包：点击右键打药 6 秒，把血量直接抬到 15；血量 >= 15 无法使用；堆叠 5。 */
    public static final Item FIRST_AID_KIT = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "first_aid_kit"),
            new MedicalItem(new Item.Properties().stacksTo(5),
                    MedicalItem.Strategy.SET_HEALTH_15, 6, 0, 0, 0.0, 0));

    /** 医疗箱：点击右键打药 8 秒（r241 从 10 秒下调），血量完全回满；满血无法使用；堆叠 1。 */
    public static final Item MEDICAL_KIT = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "medical_kit"),
            new MedicalItem(new Item.Properties().stacksTo(1),
                    MedicalItem.Strategy.FULL_HEAL, 8, 0, 0, 0.0, 0));

    /** 能量饮料：点击右键 4 秒，+2 饥饿、30 秒生命恢复 I、30 秒 +10% 移速；堆叠 10。 */
    public static final Item ENERGY_DRINK = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "energy_drink"),
            new MedicalItem(new Item.Properties().stacksTo(10),
                    MedicalItem.Strategy.BUFF_ONLY, 4, 2, 30, 0.10, 30));

    /** 止痛药：点击右键 6 秒，+4 饥饿、60 秒生命恢复 I、60 秒 +20% 移速；堆叠 5。 */
    public static final Item PAINKILLER = Registry.register(
            BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "painkiller"),
            new MedicalItem(new Item.Properties().stacksTo(5),
                    MedicalItem.Strategy.BUFF_ONLY, 6, 4, 60, 0.20, 60));

    public static final Item WARM_PAD = Registry.register(BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "warm_pad"),
            new MedicalItem(new Item.Properties().stacksTo(10), MedicalItem.Strategy.WARM_PAD, 4, 0, 0, 0, 0));
    public static final Item GRILLED_PORKCHOP = Registry.register(BuiltInRegistries.ITEM,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "grilled_porkchop"), new GrilledPorkchopItem());

    public static final Item RED_SPAWN_TOOL = Registry.register(BuiltInRegistries.ITEM, id("red_spawn_tool"), new TeamSpawnToolItem(true));
    public static final Item BLUE_SPAWN_TOOL = Registry.register(BuiltInRegistries.ITEM, id("blue_spawn_tool"), new TeamSpawnToolItem(false));
    public static final ObjectiveToolItem OBJECTIVE_TOOL = Registry.register(BuiltInRegistries.ITEM, id("objective_tool"), new ObjectiveToolItem());
    public static final AssaultRouteToolItem ASSAULT_ROUTE_TOOL = Registry.register(BuiltInRegistries.ITEM, id("assault_route_tool"), new AssaultRouteToolItem());
    public static final ShopToolItem SHOP_TOOL = Registry.register(BuiltInRegistries.ITEM, id("shop_tool"), new ShopToolItem());
    public static final com.paimeng.battleroyale.game.mode.TdmTerminalBlock TDM_TERMINAL_BLOCK = Registry.register(
            BuiltInRegistries.BLOCK, id("tdm_weapon_terminal"), new com.paimeng.battleroyale.game.mode.TdmTerminalBlock());
    public static final Item TDM_TERMINAL = Registry.register(BuiltInRegistries.ITEM, id("tdm_weapon_terminal"),
            new net.minecraft.world.item.BlockItem(TDM_TERMINAL_BLOCK, new Item.Properties()));

    public static final MatchBeaconBlock MATCH_BEACON_BLOCK = Registry.register(BuiltInRegistries.BLOCK,
            id("match_beacon"), new MatchBeaconBlock());
    public static final Item MATCH_BEACON = Registry.register(BuiltInRegistries.ITEM, id("match_beacon"),
            new net.minecraft.world.item.BlockItem(MATCH_BEACON_BLOCK, new Item.Properties()));

    private static ResourceLocation id(String path) { return new ResourceLocation(BattleRoyaleMod.MOD_ID, path); }

    private ModItems() {
    }

    /** 1.20.1：创造标签页内容改由 ItemGroupEvents 挂载（工具页 + 食物页）。 */
    public static void register() {
        var tools = net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup.builder()
                .title(net.minecraft.network.chat.Component.translatable("itemGroup.battleroyale.drawing_tools"))
                .icon(() -> SELECTION_TOOL.getDefaultInstance())
                .displayItems((parameters, output) -> {
                    output.accept(SELECTION_TOOL); output.accept(LOOT_TOOL); output.accept(CHEST_SPAWN_TOOL);
                    output.accept(RED_SPAWN_TOOL); output.accept(BLUE_SPAWN_TOOL); output.accept(SHOP_TOOL); output.accept(OBJECTIVE_TOOL);
                    output.accept(ASSAULT_ROUTE_TOOL);
                }).build();
        Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, id("drawing_tools"), tools);
        var supplies = net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup.builder()
                .title(net.minecraft.network.chat.Component.translatable("itemGroup.battleroyale.match_supplies"))
                .icon(() -> FIRST_AID_KIT.getDefaultInstance())
                .displayItems((parameters, output) -> {
                    output.accept(BANDAGE); output.accept(ENERGY_DRINK); output.accept(FIRST_AID_KIT);
                    output.accept(MEDICAL_KIT); output.accept(PAINKILLER); output.accept(SELF_REVIVER);
                    var campfire = BuiltInRegistries.ITEM.get(id("fuel_campfire"));
                    if (campfire != net.minecraft.world.item.Items.AIR) output.accept(campfire);
                    output.accept(GRILLED_PORKCHOP); output.accept(TDM_TERMINAL); output.accept(MATCH_BEACON);
                }).build();
        Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, id("match_supplies"), supplies);
        net.fabricmc.fabric.api.event.player.UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.isSpectator() && player.getItemInHand(hand).is(ASSAULT_ROUTE_TOOL)) {
                if (player instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                    ASSAULT_ROUTE_TOOL.rightClick(serverPlayer, hit.getBlockPos());
                }
                return net.minecraft.world.InteractionResult.sidedSuccess(world.isClientSide);
            }
            if (player.isSpectator() || !player.getItemInHand(hand).is(SHOP_TOOL)) {
                return net.minecraft.world.InteractionResult.PASS;
            }
            if (player instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                SHOP_TOOL.edit(serverPlayer, hit.getBlockPos(), player.isShiftKeyDown());
            }
            return net.minecraft.world.InteractionResult.sidedSuccess(world.isClientSide);
        });
        net.fabricmc.fabric.api.event.player.AttackBlockCallback.EVENT.register((player, world, hand, pos, side) -> {
            if (!player.isSpectator() && player.getItemInHand(hand).is(ASSAULT_ROUTE_TOOL)) {
                if (player instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                    ASSAULT_ROUTE_TOOL.leftClick(serverPlayer);
                    return net.minecraft.world.InteractionResult.FAIL;
                }
                return net.minecraft.world.InteractionResult.SUCCESS;
            }
            if (!player.isSpectator() && player.getItemInHand(hand).is(SHOP_TOOL)) {
                if (player instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                    SHOP_TOOL.edit(serverPlayer, pos, true);
                    return net.minecraft.world.InteractionResult.FAIL;
                }
                return net.minecraft.world.InteractionResult.SUCCESS;
            }
            if (!player.isSpectator() && player.getItemInHand(hand).getItem() instanceof TeamSpawnToolItem tool) {
                if (player instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                    tool.edit(serverPlayer, pos, true);
                    return net.minecraft.world.InteractionResult.FAIL;
                }
                return net.minecraft.world.InteractionResult.SUCCESS;
            }
            return net.minecraft.world.InteractionResult.PASS;
        });
        ItemGroupEvents.modifyEntriesEvent(CreativeModeTabs.TOOLS_AND_UTILITIES).register(entries -> {
            entries.accept(SELF_REVIVER);
            entries.accept(SELECTION_TOOL);
            entries.accept(LOOT_TOOL);
            entries.accept(CHEST_SPAWN_TOOL);
            entries.accept(SPAWN_TOOL);
        });
        // [r149 MEDICAL] 医疗物品挂「食物与饮料」创造页，测试与摆放都顺手。
        ItemGroupEvents.modifyEntriesEvent(CreativeModeTabs.FOOD_AND_DRINKS).register(entries -> {
            entries.accept(BANDAGE);
            entries.accept(FIRST_AID_KIT);
            entries.accept(MEDICAL_KIT);
            entries.accept(ENERGY_DRINK);
            entries.accept(PAINKILLER);
            entries.accept(WARM_PAD);
            entries.accept(GRILLED_PORKCHOP);
        });
    }
}
