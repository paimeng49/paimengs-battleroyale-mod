package com.paimeng.battleroyale.item;

import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.match.RoomManager;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.context.UseOnContext;

public final class TeamSpawnToolItem extends Item {
    private final boolean red;
    public TeamSpawnToolItem(boolean red) {
        super(new Properties().stacksTo(1));
        this.red = red;
    }

    @Override public InteractionResult useOn(UseOnContext ctx) {
        if (ctx.getPlayer() instanceof ServerPlayer player) edit(player, ctx.getClickedPos(), player.isShiftKeyDown());
        return InteractionResult.sidedSuccess(ctx.getLevel().isClientSide);
    }

    public void edit(ServerPlayer player, BlockPos clicked, boolean remove) {
        if (!player.hasPermissions(2)) { tell(player, "只有地图管理员可以编辑出生点"); return; }
        var level = player.serverLevel();
        var room = RoomManager.at(level.dimension());
        if (room != null && room.phase() == GamePhase.RUNNING) { tell(player, "比赛进行中不能编辑出生点"); return; }
        boolean draft = EditWorldManager.isEditWorld(level.dimension());
        GameMap map = draft ? MapEditSession.draftOf(player.getUUID()) : GameWorldManager.mapForWorld(level.dimension());
        if (map == null) { tell(player, "请在编辑副本或地图的游戏维度使用出生点工具"); return; }
        // 房间里的地图可能只是快照；只把出生点改动写回正式配置。
        GameMap actual = draft ? map : MapManager.INSTANCE.getMap(map.mapId);
        if (actual == null) { tell(player, "找不到对应的地图配置"); return; }
        actual.copyTeamSpawns(actual);
        var points = red ? actual.redSpawnPoints : actual.blueSpawnPoints;
        var other = red ? actual.blueSpawnPoints : actual.redSpawnPoints;
        String team = red ? "红方" : "蓝方";
        BlockPos feet = clicked.above();
        boolean bounded = actual.minX != actual.maxX || actual.minZ != actual.maxZ;
        if (remove) {
            var nearest = points.stream().filter(p -> p.pos().distSqr(feet) <= 9)
                    .min(java.util.Comparator.comparingDouble(p -> p.pos().distSqr(feet))).orElse(null);
            if (nearest == null) { tell(player, "附近没有" + team + "出生点"); return; }
            points.remove(nearest);
        } else {
            if ((bounded && !TeamDeathmatch.insideMap(actual, feet)) || !TeamDeathmatch.safe(level, feet)) {
                tell(player, "请点击地图内可安全站立的干燥地面"); return;
            }
            if (points.size() >= GameMap.MAX_TEAM_SPAWNS) { tell(player, team + "出生点已满（16 个）"); return; }
            var point = new GameMap.TeamSpawnPoint(feet.getX(), feet.getY(), feet.getZ());
            if (points.contains(point) || other.contains(point)) { tell(player, "该位置已有队伍出生点"); return; }
            points.add(point);
        }
        if (!draft) {
            MapManager.INSTANCE.saveMap(actual);
            if (map != actual) map.copyTeamSpawns(actual);
        }
        tell(player, (remove ? "已移除" : "已添加") + team + "出生点（当前 " + points.size() + " 个）"
                + (draft ? "，记得保存地图" : ""));
    }

    private static void tell(ServerPlayer player, String message) {
        player.displayClientMessage(Component.literal(message), true);
    }
}
