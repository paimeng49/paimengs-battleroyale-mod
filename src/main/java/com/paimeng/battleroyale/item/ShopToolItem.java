package com.paimeng.battleroyale.item;

import com.paimeng.battleroyale.game.mode.TdmShopPlacement;
import com.paimeng.battleroyale.map.EditWorldManager;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.map.MapEditSession;
import com.paimeng.battleroyale.map.MapManager;
import com.paimeng.battleroyale.match.RoomManager;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;

import java.util.Comparator;

public final class ShopToolItem extends Item {
    public ShopToolItem() {
        super(new Properties().stacksTo(1));
    }

    public void edit(ServerPlayer player, BlockPos clicked, boolean remove) {
        if (!player.hasPermissions(2)) { tell(player, "只有地图管理员可以编辑商店点位"); return; }
        var level = player.serverLevel();
        var room = RoomManager.at(level.dimension());
        if (room != null) { tell(player, "请在编辑副本或地图预览维度标记商店，已创建的房间不会更改"); return; }
        boolean draft = EditWorldManager.isEditWorld(level.dimension());
        GameMap map = draft ? MapEditSession.draftOf(player.getUUID()) : GameWorldManager.mapForWorld(level.dimension());
        if (map == null) { tell(player, "请在编辑副本或地图预览维度使用商店绘制工具"); return; }
        map.copyShopPoints(map);
        var points = map.shopPoints;
        BlockPos target = clicked.above();
        if (remove) {
            GameMap.ShopPoint nearest = points.stream()
                    .min(Comparator.comparingDouble(p -> distance(p, clicked, target))).orElse(null);
            if (nearest == null || distance(nearest, clicked, target) > 9) {
                tell(player, "附近 3 格内没有商店点位");
                return;
            }
            points.remove(nearest);
        } else {
            var selection = MapEditSession.selectionOf(player.getUUID());
            boolean inside = draft ? !selection.isComplete() || (target.getX() >= selection.minX()
                    && target.getX() <= selection.maxX() && target.getZ() >= selection.minZ() && target.getZ() <= selection.maxZ())
                    : com.paimeng.battleroyale.game.mode.TeamDeathmatch.insideMap(map, target);
            if (!inside || !TdmShopPlacement.safe(level, target)) {
                tell(player, "请点击地图内干燥、稳固且上方有空位的地面");
                return;
            }
            GameMap.ShopPoint point = new GameMap.ShopPoint(target.getX(), target.getY(), target.getZ());
            if (points.contains(point)) { tell(player, "该位置已有商店点位"); return; }
            if (points.size() >= GameMap.MAX_SHOP_POINTS) { tell(player, "商店点位已满（64 个）"); return; }
            points.add(point);
        }
        if (!draft) {
            MapManager.INSTANCE.saveMap(map);
            var openDraft = MapEditSession.DRAFTS.get(player.getUUID());
            if (openDraft != null && map.mapId.equals(openDraft.mapId)) openDraft.copyShopPoints(map);
        }
        tell(player, (remove ? "已删除商店点位" : "已添加商店点位") + "（当前 " + points.size() + " 个）"
                + (draft ? "，记得点「保存地图」" : ""));
    }

    private static double distance(GameMap.ShopPoint point, BlockPos clicked, BlockPos above) {
        BlockPos pos = point.pos();
        return Math.min(pos.distSqr(clicked), pos.distSqr(above));
    }

    private static void tell(ServerPlayer player, String message) {
        player.displayClientMessage(Component.literal(message), true);
    }
}
