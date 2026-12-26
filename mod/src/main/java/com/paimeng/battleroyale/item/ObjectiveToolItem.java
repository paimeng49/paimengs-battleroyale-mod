package com.paimeng.battleroyale.item;

import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.network.MapListSync;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

public final class ObjectiveToolItem extends Item {
    private static final String CORNER = "AssaultCorner", CONTEXT = "AssaultCornerContext";

    public ObjectiveToolItem() { super(new Properties().stacksTo(1)); }

    @Override public InteractionResult useOn(UseOnContext ctx) {
        if (ctx.getPlayer() instanceof ServerPlayer player) edit(player, ctx.getItemInHand(), ctx.getClickedPos());
        return InteractionResult.sidedSuccess(ctx.getLevel().isClientSide);
    }

    @Override public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (!player.isShiftKeyDown()) return InteractionResultHolder.pass(stack);
        if (player instanceof ServerPlayer serverPlayer) edit(serverPlayer, stack, null);
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }

    private static void edit(ServerPlayer player, ItemStack tool, BlockPos clicked) {
        if (!player.hasPermissions(2)) { tell(player, "只有地图管理员可以编辑据点。"); return; }
        var dimension = player.level().dimension();
        if (RoomManager.at(dimension) != null) { tell(player, "请回到地图编辑副本修改据点；已创建的比赛房间不会更改。"); return; }
        boolean draft = EditWorldManager.isEditWorld(dimension);
        GameMap worldMap = draft ? MapEditSession.draftOf(player.getUUID()) : GameWorldManager.mapForWorld(dimension);
        GameMap map = worldMap == null || draft ? worldMap : MapManager.INSTANCE.getMap(worldMap.mapId);
        if (map == null) { tell(player, "请在地图编辑副本中使用据点工具。"); return; }
        String key = player.getUUID() + "/" + dimension.location() + "/" + map.mapId;
        var tag = tool.getOrCreateTag();
        if (player.isShiftKeyDown()) {
            tag.remove(CORNER);
            tag.remove(CONTEXT);
            map.assaultObjective = null;
            save(player, map, draft);
            tell(player, "已清除据点" + (draft ? "，请保存地图。" : "。"));
            return;
        }
        if (clicked == null) return;
        if (!tag.contains(CORNER, Tag.TAG_LONG) || !key.equals(tag.getString(CONTEXT))) {
            tag.putLong(CORNER, clicked.asLong());
            tag.putString(CONTEXT, key);
            tell(player, "已设置角 A：" + clicked.toShortString() + "，再次右键方块设置角 B。");
            return;
        }
        BlockPos a = BlockPos.of(tag.getLong(CORNER));
        map.assaultObjective = new GameMap.ObjectiveArea(Math.min(a.getX(), clicked.getX()), Math.min(a.getY(), clicked.getY()),
                Math.min(a.getZ(), clicked.getZ()), Math.max(a.getX(), clicked.getX()), Math.max(a.getY(), clicked.getY()),
                Math.max(a.getZ(), clicked.getZ()));
        tag.remove(CORNER);
        tag.remove(CONTEXT);
        save(player, map, draft);
        tell(player, "已设置角 B 并完成据点选区" + (draft ? "，请保存地图。" : "。"));
    }

    private static void save(ServerPlayer player, GameMap map, boolean draft) {
        if (!draft) {
            MapManager.INSTANCE.saveMap(map);
            MapListSync.send(player);
        }
    }

    private static void tell(ServerPlayer player, String message) {
        player.displayClientMessage(Component.literal(message), true);
    }
}
