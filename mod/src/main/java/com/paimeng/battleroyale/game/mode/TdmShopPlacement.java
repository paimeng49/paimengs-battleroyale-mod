package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.FuelCampfire;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.match.MatchRoom;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

import java.util.HashSet;
import java.util.Set;

/** 只在比赛房间维度首次就绪时生成，不写源存档，也不登记跨房间状态。 */
public final class TdmShopPlacement {
    private TdmShopPlacement() {}

    public static void generate(ServerLevel level, MatchRoom room) {
        if (!(room.mode() instanceof TeamDeathmatch) || !room.dimension.equals(level.dimension())
                || room.map.shopPoints.isEmpty()) return;
        Set<BlockPos> reserved = new HashSet<>();
        for (var point : room.map.shopPoints) reserved.add(point.pos());
        for (var point : room.map.shopPoints) {
            BlockPos target = point.pos();
            try {
                if (!TeamDeathmatch.insideMap(room.map, target)) {
                    warn(room, target, "不在地图选区内");
                    continue;
                }
                BlockPos spot = find(level, room.map, target, reserved);
                if (spot == null || !level.setBlock(spot, ModItems.TDM_TERMINAL_BLOCK.defaultBlockState(), Block.UPDATE_ALL)) {
                    warn(room, target, "附近没有安全空位或方块放置失败");
                } else {
                    reserved.add(spot);
                }
            } catch (RuntimeException ex) {
                BattleRoyaleMod.LOGGER.warn("房间 {} 的商店点位 {} 生成终端失败", room.roomId, target, ex);
            }
        }
    }

    private static void warn(MatchRoom room, BlockPos target, String reason) {
        BattleRoyaleMod.LOGGER.warn("房间 {} 的商店点位 {} 未生成终端：{}", room.roomId, target, reason);
    }

    private static BlockPos find(ServerLevel level, GameMap map, BlockPos target, Set<BlockPos> reserved) {
        Set<Long> loaded = new HashSet<>();
        for (int dy = 0; dy <= 2; dy++) {
            BlockPos pos = target.above(dy);
            if (candidate(level, map, target, pos, reserved, loaded)) return pos;
        }
        int[] heights = {0, 1, -1, 2, -2};
        for (int radius = 1; radius <= 2; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.abs(dx) + Math.abs(dz) != radius) continue;
                    for (int dy : heights) {
                        BlockPos pos = target.offset(dx, dy, dz);
                        if (candidate(level, map, target, pos, reserved, loaded)) return pos;
                    }
                }
            }
        }
        return null;
    }

    private static boolean candidate(ServerLevel level, GameMap map, BlockPos target, BlockPos pos,
                                     Set<BlockPos> reserved, Set<Long> loaded) {
        if (!TeamDeathmatch.insideMap(map, pos) || !level.getWorldBorder().isWithinBounds(pos)
                || pos.getY() <= level.getMinBuildHeight() || pos.getY() >= level.getMaxBuildHeight() - 1
                || (!pos.equals(target) && reserved.contains(pos))) return false;
        int x = pos.getX() >> 4, z = pos.getZ() >> 4;
        if (loaded.add(((long) x << 32) | (z & 0xffffffffL))) level.getChunk(x, z);
        return safe(level, pos) && level.getEntities((Entity) null, new AABB(pos), entity -> !entity.isSpectator()).isEmpty();
    }

    public static boolean safe(ServerLevel level, BlockPos pos) {
        if (!TeamDeathmatch.safe(level, pos)) return false;
        var floor = level.getBlockState(pos.below());
        return !floor.is(ModItems.TDM_TERMINAL_BLOCK) && !floor.is(Blocks.CAMPFIRE)
                && !floor.is(Blocks.SOUL_CAMPFIRE) && !floor.is(FuelCampfire.BLOCK);
    }
}
