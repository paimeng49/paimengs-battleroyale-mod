package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import java.util.*;

/** 攻防局部 A*：只把当前路段交给原版导航执行，不跨区块加载地形。 */
final class AssaultPath {
    private final BattleRoyaleBot bot;
    private final Map<BlockPos,Integer> avoided = new LinkedHashMap<>();
    AssaultPath(BattleRoyaleBot bot) { this.bot = bot; }

    void avoid(BlockPos pos) {
        if (avoided.size() >= 12) avoided.remove(avoided.keySet().iterator().next());
        avoided.put(pos, bot.tickCount + 160);
    }

    private boolean inside(ServerLevel world, BlockPos p) {
        return TeamDeathmatch.insideMap(bot.map,p) && world.hasChunkAt(p)
                && world.getWorldBorder().isWithinBounds(p) && !world.isOutsideBuildHeight(p.above())
                && !world.isOutsideBuildHeight(p.below());
    }

    private AABB body(BlockPos p) {
        double r = bot.getBbWidth() * .5;
        return new AABB(p.getX()+.5-r,p.getY(),p.getZ()+.5-r,
                p.getX()+.5+r,p.getY()+bot.getBbHeight(),p.getZ()+.5+r);
    }

    // 关门时仅豁免可手动打开的门本身；不把铁门、栅栏和门上的障碍当空气。
    boolean stand(ServerLevel world, BlockPos p) {
        if (!inside(world,p) || !world.getFluidState(p).isEmpty() || !world.getFluidState(p.above()).isEmpty()
                || !world.getBlockState(p.below()).isFaceSturdy(world,p.below(),Direction.UP)) return false;
        var floor = world.getBlockState(p.below());
        if (floor.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK) || floor.is(BlockTags.CAMPFIRES)) return false;
        var s = world.getBlockState(p);
        if (s.is(BlockTags.FIRE) || s.getBlock() instanceof DoorBlock && !s.is(BlockTags.WOODEN_DOORS)) return false;
        if (world.noCollision(bot,body(p))) return true;
        return s.getBlock() instanceof FenceGateBlock && !s.getValue(FenceGateBlock.OPEN)
                && world.getBlockState(p.above()).getCollisionShape(world,p.above()).isEmpty();
    }

    BlockPos near(ServerLevel world, BlockPos p) {
        for (int i=0;i<=4;i++) {
            if (stand(world,p.above(i))) return p.above(i);
            if (i>0 && stand(world,p.below(i))) return p.below(i);
        }
        return null;
    }

    private BlockPos step(ServerLevel world, BlockPos from, BlockPos p, Map<BlockPos,Boolean> cache) {
        if (!inside(world,p)) return null;
        for (int dy : new int[]{0,1,-1,-2,-3}) {
            BlockPos next = p.above(dy);
            if (!cache.computeIfAbsent(next, k -> stand(world,k))) continue;
            if (dy>0 && !world.noCollision(bot,body(from).expandTowards(0,1,0))) continue;
            if (dy<0 && !world.noCollision(bot,body(next).expandTowards(0,-dy,0))) continue;
            return next;
        }
        return null;
    }

    private record Visit(BlockPos pos, Visit prev, double cost, double remaining) {}
    private double estimate(BlockPos p, BlockPos target) {
        return Math.abs(target.getX()-p.getX()) + Math.abs(target.getZ()-p.getZ())
                + .35*Math.abs(target.getY()-p.getY());
    }

    Path plan(ServerLevel world, BlockPos target) {
        avoided.values().removeIf(t -> t <= bot.tickCount);
        BlockPos start = bot.blockPosition();
        var queue = new PriorityQueue<Visit>(Comparator.comparingDouble((Visit v) -> v.cost+v.remaining)
                .thenComparingDouble(Visit::remaining));
        var costs = new HashMap<BlockPos,Double>();
        var cache = new HashMap<BlockPos,Boolean>();
        Visit best = new Visit(start,null,0,estimate(start,target));
        queue.add(best);
        costs.put(start,0.0);
        for (int budget=320; budget>0 && !queue.isEmpty(); budget--) {
            Visit v = queue.remove();
            if (v.cost > costs.get(v.pos)) continue;
            if (v.pos.equals(target)) { best=v; break; }
            if (v.remaining<best.remaining && !avoided.containsKey(v.pos)) best=v;
            if (v.pos.distSqr(start)>=24*24) continue;
            for (Direction d : Direction.Plane.HORIZONTAL) {
                BlockPos n=step(world,v.pos,v.pos.relative(d),cache);
                if (n==null) continue;
                double cost=v.cost+1+.4*Math.abs(n.getY()-v.pos.getY())+(avoided.containsKey(n)?24:0);
                if (cost>=costs.getOrDefault(n,Double.MAX_VALUE)) continue;
                costs.put(n,cost);
                queue.add(new Visit(n,v,cost,estimate(n,target)));
            }
        }
        if (best.prev==null) return null;
        var nodes=new ArrayList<Node>();
        for (Visit v=best;v.prev!=null;v=v.prev) {
            BlockPos p=v.pos;
            nodes.add(new Node(p.getX(),p.getY(),p.getZ()));
        }
        Collections.reverse(nodes);
        return new Path(nodes,best.pos,true);
    }
}
