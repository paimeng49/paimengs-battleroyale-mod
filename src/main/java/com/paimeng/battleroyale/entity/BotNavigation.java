package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.game.mode.AssaultObjective;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.match.MatchRoom;
import com.paimeng.battleroyale.match.RoomManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.pathfinder.Path;

import java.util.LinkedHashSet;

/** 四种模式的路径、脱困、受限挖掘与垫脚；状态全部跟随单个人机实例。 */
final class BotNavigation {
    // 单格挖掘与连续挖掘上限：1~2 格厚、2 格高的普通墙最多需要 4 块。
    private static final float MAX_DIG_HARDNESS = 4.0f;
    private static final int DIG_BLOCK_TIMEOUT = 100;
    private static final int DIG_SESSION_TIMEOUT = 240;
    private static final int DIG_MAX_BLOCKS = 4;
    private static final int DIG_MAX_DEPTH = 2;
    private static final int PILLAR_TIMEOUT = 14;
    private static final int PILLAR_MAX_STEPS = 2;

    private final BattleRoyaleBot bot;
    private BlockPos goal, plannedGoal, nextPatrol, jumpFoot;
    private Object intent, ignoredIntent;
    private int checkAt, sampleAt, stuckTicks, stage, recoverAt, editAt, ignoredUntil, jumpUntil;
    private Vec3 lastPos;
    private boolean active, configured, assault, classicMode;

    // 逐 tick 挖掘/垫脚状态（仅属于当前人机实例）。
    private BlockPos digPos, digFeet, pillarFoot;
    private Vec3 editAnchor;
    private Direction digDir;
    private float digProgress;
    private int digBroken, digBlockAt, digStartedAt, pillarSteps, pillarUntil;
    private int wideDetourUntil;
    private double editSpeed;
    private GameMap.ObjectiveArea editObjective;
    private int logAt, logPosX, logPosY, logPosZ;
    private String logKey = "";

    private AssaultPath paths;
    private AssaultTactics tactics;
    private int progressAt, reportAt, pinnedTicks;
    private Vec3 anchor;
    private double bestDistance;
    private BlockPos progressGoal;

    private enum RouteIntent { WAYPOINT }
    enum RouteStep { FOLLOWING, COMPLETE, ABANDONED }
    private GameMap.AssaultRoute assaultRoute;
    private boolean scatterRoute, routeOffsetChecked;
    private int routeIndex, routeTicks, routeIdleTicks, routeMisses;
    private BlockPos routeTarget;
    private double routeBestDistance;

    BotNavigation(BattleRoyaleBot bot) { this.bot = bot; }

    void assignAssaultRoute(GameMap.AssaultRoute route, boolean scatter) {
        assaultRoute = route;
        scatterRoute = scatter;
        routeIndex = routeTicks = routeIdleTicks = routeMisses = 0;
        routeTarget = null;
        routeOffsetChecked = false;
    }

    boolean hasAssaultRoute() { return assaultRoute != null; }

    /** 仅在非交战时调用：交战可以替换导航目标，但不会动本路线的点序或超时预算。 */
    RouteStep followAssaultRoute(ServerLevel level, GameMap.ObjectiveArea objective) {
        BlockPos point = assaultRoute.points().get(routeIndex).pos();
        if (!TeamDeathmatch.insideMap(bot.map, point) || level.isOutsideBuildHeight(point)
                || !level.getWorldBorder().isWithinBounds(point)) return finishRoutePoint(level, false);
        if (routeTarget == null) {
            routeTarget = point;
            routeBestDistance = Double.POSITIVE_INFINITY;
        }
        if (scatterRoute && !routeOffsetChecked && level.hasChunkAt(point)) {
            routeOffsetChecked = true;
            routeTarget = scatteredPoint(level, point, objective);
            if (!routeTarget.equals(point)) {
                routeBestDistance = Double.POSITIVE_INFINITY;
                stop();
            }
        }
        Vec3 target = Vec3.atBottomCenterOf(routeTarget);
        double distance = bot.position().distanceTo(target);
        if (distance <= (routeTarget.equals(point) ? 1.75 : 1.0) && Math.abs(bot.getY() - target.y) <= .85
                && level.hasChunkAt(routeTarget) && clearRoutePoint(level, bot.position(), target)) {
            return finishRoutePoint(level, true);
        }
        if (!RouteIntent.WAYPOINT.equals(intent) || distance < routeBestDistance - .5) {
            // 交战后可能从另一侧回来，重新测距离，但不白送额外的尝试时间。
            if (distance < routeBestDistance - .5) routeIdleTicks = 0;
            routeBestDistance = distance;
            pinnedTicks = 0;
        }
        routeTicks++;
        routeIdleTicks++;
        if (routeIdleTicks >= 110 && !routeTarget.equals(point)) {
            // 偏移点被堵时先试作者原点，别因为随机偏移误跳过正确的点。
            routeTarget = point;
            routeBestDistance = Double.POSITIVE_INFINITY;
            routeIdleTicks = 0;
            stop();
        } else if (routeIdleTicks >= 300 || routeTicks >= 900) {
            return finishRoutePoint(level, false);
        }
        // null 不启用据点入口搜索；挖掘、垫脚仍由原导航的地图权限和据点保护检查拦截。
        tick(level, routeTarget, RouteIntent.WAYPOINT, 1.16, true, null);
        return RouteStep.FOLLOWING;
    }

    private RouteStep finishRoutePoint(ServerLevel level, boolean arrived) {
        stop();
        routeTarget = null;
        routeOffsetChecked = false;
        routeTicks = routeIdleTicks = 0;
        if (arrived) routeMisses = 0;
        else {
            routeMisses++;
            paths.avoid(bot.blockPosition());
            if (bot.tickCount >= reportAt) {
                reportAt = bot.tickCount + 200;
                BattleRoyaleMod.LOGGER.info("[BR-BOT-NAV] {} bot={} 路线 #{} 跳过第 {} 点",
                        level.dimension().location(), bot.getId(), assaultRoute.id(), routeIndex + 1);
            }
        }
        if (++routeIndex == assaultRoute.points().size() || routeMisses >= 2) {
            assaultRoute = null;
            return arrived ? RouteStep.COMPLETE : RouteStep.ABANDONED;
        }
        return RouteStep.FOLLOWING;
    }

    private BlockPos scatteredPoint(ServerLevel level, BlockPos point, GameMap.ObjectiveArea objective) {
        Direction side = Direction.NORTH;
        for (int i = bot.getRandom().nextInt(4); i > 0; i--) side = side.getClockWise();
        for (int i = 0; i < 4; i++, side = side.getClockWise()) {
            BlockPos offset = point.relative(side);
            if (objective.contains(point) == objective.contains(offset) && paths.stand(level, offset)
                    && clearRoutePoint(level, Vec3.atBottomCenterOf(point), Vec3.atBottomCenterOf(offset))) return offset;
        }
        return point;
    }

    private boolean clearRoutePoint(ServerLevel level, Vec3 from, Vec3 to) {
        return level.clip(new ClipContext(from.add(0, .8, 0), to.add(0, .8, 0),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bot)).getType() == HitResult.Type.MISS;
    }

    void assaultTick(ServerLevel level, int clock, BlockPos home, BotGun gun, ItemStack supplies) {
        if (tactics == null) {
            paths = new AssaultPath(bot);
            tactics = new AssaultTactics(bot, this, paths, home);
            configure(true, false);
            bot.getNavigation().stop();
        }
        var path = bot.getNavigation().getPath();
        if (path != null && !path.isDone()) {
            BlockPos next = path.getNextNodePos();
            if (next.distSqr(bot.blockPosition()) <= 4) {
                openAt(level, next);
                if (next.getY() > bot.getY()+.6 && bot.onGround()) bot.getJumpControl().jump();
            }
        }
        if (active && goal != null && !RouteIntent.WAYPOINT.equals(intent) && !arrived(goal)) {
            // 后撤、探头和追敌会切换 intent，另计实际尝试移动却留在原地的时间。
            if (anchor == null || bot.position().subtract(anchor).horizontalDistanceSqr() >= 1) {
                anchor = bot.position();
                pinnedTicks = 0;
            }
            if (!isEditing()) pinnedTicks++;
            double distance = Math.sqrt(goal.distSqr(bot.blockPosition()));
            if (progressGoal == null || progressGoal.distSqr(goal)>16 || distance < bestDistance-.75) {
                progressAt = bot.tickCount;
                progressGoal = goal;
                bestDistance = distance;
            }
            if (pinnedTicks >= 200 || bot.tickCount-progressAt >= 300) {
                pinnedTicks = 0;
                abandon(level);
            }
        }
        tactics.tick(level,clock,gun,supplies);
    }

    void alert(BlockPos lastSeen) {
        if (tactics != null) tactics.alert(lastSeen);
    }

    private void abandon(ServerLevel level) {
        if (bot.tickCount >= reportAt) {
            reportAt = bot.tickCount + 200;
            BattleRoyaleMod.LOGGER.info("[BR-BOT-NAV] {} bot={} 脱困超时，放弃子目标 {}",level.dimension().location(),bot.getId(),goal);
        }
        paths.avoid(bot.blockPosition());
        ignoredIntent = intent;
        ignoredUntil = bot.tickCount + 120;
        tactics.reroute();
        stop();
        progressGoal = null;
        recoverAt = checkAt = bot.tickCount + 8;
    }

    boolean ignores(Object purpose) { return purpose.equals(ignoredIntent) && bot.tickCount < ignoredUntil; }

    boolean isEditing() { return digPos != null || digFeet != null || pillarFoot != null; }

    boolean isActive() { return active; }

    void stop() {
        if (active) bot.getNavigation().stop();
        clearEdit();
        active = false;
        intent = null;
        goal = plannedGoal = nextPatrol = jumpFoot = null;
        lastPos = null;
        stuckTicks = stage = 0;
    }

    private void clearEdit() {
        digPos = digFeet = null;
        digDir = null;
        digProgress = 0;
        digBroken = 0;
        digBlockAt = digStartedAt = 0;
        pillarFoot = null;
        pillarUntil = 0;
        pillarSteps = 0;
        editAnchor = null;
    }

    private void configure(boolean assaultMode, boolean classic) {
        assault = assaultMode;
        classicMode = classic;
        configured = true;
        if (bot.getNavigation() instanceof GroundPathNavigation ground) {
            ground.setCanOpenDoors(true);
            ground.setCanPassDoors(true);
            // 经典/极寒沿用构造函数里的 canFloat(true)，团队竞技与攻防保持原设置。
            ground.setCanFloat(classic);
            ground.setAvoidSun(false);
        }
    }

    void patrol(ServerLevel level, BlockPos center, int radius, boolean assaultMode) {
        if (nextPatrol == null || !"巡逻".equals(intent) || (bot.tickCount >= checkAt
                && (bot.getNavigation().isDone() && arrived(nextPatrol)))) {
            if (bot.tickCount < checkAt) return;
            int dx = bot.getRandom().nextInt(2 * radius + 1) - radius;
            int dz = bot.getRandom().nextInt(2 * radius + 1) - radius;
            nextPatrol = center.offset(dx, 0, dz);
            if (arrived(nextPatrol)) nextPatrol = center.offset(dx + 2, 0, dz);
            BlockPos stand = footing(level, nextPatrol);
            if (stand != null && !arrived(stand)) nextPatrol = stand;
            if ("巡逻".equals(intent)) intent = null;
        }
        tick(level, nextPatrol, "巡逻", .95, assaultMode, null);
    }

    /** 经典/极寒追敌接入同一套卡住恢复与受限破障，但保留原导航参数和速度。 */
    void tickClassic(ServerLevel level, BlockPos wanted, Object purpose, double speed) {
        tick(level, wanted, purpose, speed, false, null, true);
    }

    void tick(ServerLevel level, BlockPos wanted, Object purpose, double speed, boolean assaultMode, GameMap.ObjectiveArea objective) {
        tick(level, wanted, purpose, speed, assaultMode, objective, false);
    }

    private void tick(ServerLevel level, BlockPos wanted, Object purpose, double speed, boolean assaultMode,
                      GameMap.ObjectiveArea objective, boolean classic) {
        if (!configured || assault != assaultMode || classicMode != classic) configure(assaultMode, classic);
        active = true;
        editSpeed = speed;
        editObjective = objective;
        int now = bot.tickCount;
        if (isEditing() && !purpose.equals(intent)) clearEdit();
        if (isEditing()) return;
        if (!purpose.equals(intent)) {
            // 交火时后撤窗口可能短于普通寻路间隔，切换目的地时立即规划。
            if (assault) {
                checkAt = recoverAt = now;
                progressGoal = null;
            }
            bot.getNavigation().stop();
            intent = purpose;
            plannedGoal = jumpFoot = null;
            lastPos = null;
            stuckTicks = stage = 0;
        }
        goal = wanted;
        if (now < checkAt) return;
        checkAt = now + 12 + Math.floorMod(bot.getId(), 5);
        if (jumpFoot != null) return;
        if (purpose.equals(ignoredIntent) && now < ignoredUntil) return;
        if (objective == null && arrived(wanted)) {
            bot.getNavigation().stop();
            lastPos = null;
            stuckTicks = stage = 0;
            return;
        }
        if (lastPos == null) {
            lastPos = bot.position();
            sampleAt = now;
        } else if (now - sampleAt >= 24) {
            boolean moving = bot.position().subtract(lastPos).horizontalDistanceSqr() >= .25;
            stuckTicks = moving ? 0 : stuckTicks + now - sampleAt;
            if (moving && stage != 0 && now >= recoverAt && !bot.getNavigation().isDone()) stage = 0;
            lastPos = bot.position();
            sampleAt = now;
        }
        openPassage(level, forward());
        if (plannedGoal != null && stuckTicks >= 24 && now >= recoverAt) {
            recover(level, speed, objective != null);
            return;
        }
        // 给中间路点留出执行时间，避免移动中的敌人每次变坐标都把绕路覆盖掉。
        if (stage != 0 && now < recoverAt) return;
        boolean targetMoved = objective == null && plannedGoal != null && plannedGoal.distSqr(goal) >= 4;
        if (plannedGoal == null || targetMoved || bot.getNavigation().isDone()) {
            // 最近入口坐标随攻方移动而变化，但已找到的进点路径不应被它打断。
            if (targetMoved) bot.getNavigation().stop();
            plannedGoal = goal;
            if (!route(level, speed, objective)) {
                // 没有完整路径也用同一套脱困顺序，不反复走到同一堵墙边。
                stuckTicks = Math.max(stuckTicks, 24);
                if (now >= recoverAt) recover(level, speed, objective != null);
            }
        }
    }

    /** 每个游戏 tick 调用一次：逐 tick 推进挖掘或垫脚，期间暂停原版寻路。 */
    void tickEdits(ServerLevel level) {
        if (editAnchor != null && bot.position().distanceToSqr(editAnchor) > 4) {
            // 已经离开上次施工点，连续次数重新计数。
            editAnchor = null;
            digBroken = 0;
            pillarSteps = 0;
        }
        if (digFeet != null) tickDig(level);
        else if (pillarFoot != null) tickPillar(level);
    }

    /** 起跳后短暂查看高度并尝试垫脚；由 tickEdits 接管，保留旧名兼容调用。 */
    void finishStep(ServerLevel level) {
        tickEdits(level);
    }

    private void tickDig(ServerLevel level) {
        int now = bot.tickCount;
        bot.getNavigation().stop();
        if (!bot.map.botCanBreakBlocks) {
            log(level, "dig 失败：地图禁止破坏方块", null);
            failEdit(level);
            return;
        }
        if (digPos == null) {
            BlockPos next = nextDigTarget(level);
            if (next == null) {
                log(level, "dig 完成，重新寻路", digFeet);
                finishEdit(level);
                return;
            }
            if (digBroken >= DIG_MAX_BLOCKS) {
                log(level, "dig 达到连续挖掘上限 " + DIG_MAX_BLOCKS + " 格，放弃并加大侧向绕行", next);
                failEdit(level);
                return;
            }
            String deny = digDenyReason(level, next);
            if (deny != null) {
                log(level, "dig 被拒绝：" + deny, next);
                failEdit(level);
                return;
            }
            digPos = next.immutable();
            digProgress = 0;
            digBlockAt = now;
            if (digStartedAt == 0) digStartedAt = now;
        }
        String deny = digDenyReason(level, digPos);
        if (deny != null) {
            log(level, "dig 被拒绝：" + deny, digPos);
            failEdit(level);
            return;
        }
        if (now - digBlockAt > DIG_BLOCK_TIMEOUT) {
            log(level, "dig 单格挖掘超时，放弃并加大侧向绕行", digPos);
            failEdit(level);
            return;
        }
        if (digStartedAt > 0 && now - digStartedAt > DIG_SESSION_TIMEOUT) {
            log(level, "dig 连续挖掘总时长超时，放弃并加大侧向绕行", digPos);
            failEdit(level);
            return;
        }
        if (now % 5 == 0) bot.swing(InteractionHand.MAIN_HAND);
        BlockState state = level.getBlockState(digPos);
        float hardness = Math.max(.05f, state.getDestroySpeed(level, digPos));
        digProgress += 1f / Math.min(100f, Math.max(6f, hardness * 20f));
        if (digProgress < 1f) return;
        if (!level.destroyBlock(digPos, false, bot)) {
            log(level, "dig 破坏方块失败，放弃并加大侧向绕行", digPos);
            failEdit(level);
            return;
        }
        digBroken++;
        digPos = null;
        digProgress = 0;
        if (digBroken >= DIG_MAX_BLOCKS && nextDigTarget(level) != null) {
            log(level, "dig 达到连续挖掘上限 " + DIG_MAX_BLOCKS + " 格，放弃并加大侧向绕行", digFeet);
            failEdit(level);
        }
    }

    /** 只挖正前方 1~2 格厚、脚+头两格高的通道；不挖脚下、液体旁、方块实体与不可破坏方块。 */
    private BlockPos nextDigTarget(ServerLevel level) {
        if (digFeet == null || digDir == null) return null;
        for (int depth = 1; depth <= DIG_MAX_DEPTH; depth++) {
            BlockPos base = digFeet.relative(digDir, depth);
            for (int dy = 0; dy <= 1; dy++) {
                BlockPos pos = base.above(dy);
                if (!level.hasChunkAt(pos) || level.isOutsideBuildHeight(pos)) continue;
                BlockState state = level.getBlockState(pos);
                if (state.getCollisionShape(level, pos).isEmpty()) continue;
                return pos;
            }
        }
        return null;
    }

    /** 统一返回拒绝原因；null 表示可以挖。每次调用都读取实时世界状态。 */
    private String digDenyReason(ServerLevel level, BlockPos pos) {
        if (!bot.map.botCanBreakBlocks) return "地图禁止破坏方块";
        if (pos.equals(bot.blockPosition().below())) return "不能挖脚下方块";
        if (!canEdit(level, pos)) {
            var room = RoomManager.at(level.dimension());
            var protection = AssaultObjective.at(level);
            if (protection != null && (protection.contains(pos)
                    || protection.bounds().intersects(bot.getBoundingBox().expandTowards(0, -0.01, 0)))) {
                return "保护区内禁止改方块";
            }
            if (room == null || room.state != MatchRoom.State.READY || room.phase() != GamePhase.RUNNING) {
                return "房间状态不允许改方块";
            }
            if (!level.getGameRules().getBoolean(net.minecraft.world.level.GameRules.RULE_MOBGRIEFING)) {
                return "mobGriefing 已关闭";
            }
            return "地图外、区块未加载或超出世界边界";
        }
        for (Direction direction : Direction.values()) {
            var fluid = level.getFluidState(pos.relative(direction));
            if (fluid.isSource() && (fluid.is(FluidTags.WATER) || fluid.is(FluidTags.LAVA))) {
                return "靠近水源或岩浆源";
            }
        }
        if (!level.getFluidState(pos).isEmpty()) return "方块本身含液体";
        if (level.getBlockEntity(pos) != null) return "方块实体不可挖";
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return "空气不需要挖";
        if (state.hasBlockEntity()) return "方块实体不可挖";
        if (state.is(Blocks.BEDROCK) || state.is(Blocks.BARRIER) || state.is(Blocks.COMMAND_BLOCK)
                || state.is(Blocks.REPEATING_COMMAND_BLOCK) || state.is(Blocks.CHAIN_COMMAND_BLOCK)
                || state.is(Blocks.STRUCTURE_BLOCK) || state.is(Blocks.STRUCTURE_VOID)
                || state.is(Blocks.JIGSAW) || state.is(Blocks.END_PORTAL_FRAME) || state.is(Blocks.END_PORTAL)
                || state.is(Blocks.END_GATEWAY) || state.is(Blocks.NETHER_PORTAL)
                || state.is(BlockTags.WITHER_IMMUNE)) {
            return "不可破坏方块";
        }
        float hardness = state.getDestroySpeed(level, pos);
        if (hardness < 0) return "不可破坏方块";
        if (hardness > MAX_DIG_HARDNESS) return "方块过坚硬";
        return null;
    }

    private void finishEdit(ServerLevel level) {
        double speed = editSpeed;
        var objective = editObjective;
        clearEdit();
        plannedGoal = null;
        bot.getNavigation().stop();
        lastPos = bot.position();
        sampleAt = bot.tickCount;
        stuckTicks = 0;
        stage = 0;
        // 挖完立刻按当前世界重新 createPath，失败则下个检查周期继续脱困。
        if (goal != null && speed > 0) route(level, speed, objective);
    }

    private void failEdit(ServerLevel level) {
        double speed = editSpeed > 0 ? editSpeed : 1.0;
        boolean attackingObjective = editObjective != null;
        clearEdit();
        bot.getNavigation().stop();
        plannedGoal = null;
        wideDetourUntil = bot.tickCount + 200;
        stuckTicks = 24;
        lastPos = bot.position();
        sampleAt = bot.tickCount;
        stage = 1;
        recoverAt = 0;
        // 直接进入下一阶段：加大侧向绕行距离。
        recover(level, speed, attackingObjective);
    }

    private void startDig(ServerLevel level, BlockPos feet, Direction forward) {
        clearEdit();
        digFeet = feet.immutable();
        digDir = forward;
        digStartedAt = bot.tickCount;
        digBlockAt = bot.tickCount;
        editAnchor = bot.position();
        bot.getNavigation().stop();
    }

    private boolean startPillar(ServerLevel level, BlockPos feet) {
        if (!bot.map.botCanPlaceBlocks || bot.tickCount < editAt || !bot.onGround()) return false;
        if (pillarSteps >= PILLAR_MAX_STEPS) {
            log(level, "pillar 失败：连续垫脚达到上限 " + PILLAR_MAX_STEPS + " 格，放弃并加大侧向绕行", feet);
            failEdit(level);
            return true;
        }
        if (!hasPlaceable(level)) {
            log(level, "pillar 失败：快捷栏没有可用方块，放弃并加大侧向绕行", feet);
            failEdit(level);
            return true;
        }
        if (!level.isEmptyBlock(feet.above()) || !level.isEmptyBlock(feet.above(2))) {
            log(level, "pillar 失败：头顶空间不足", feet);
            failEdit(level);
            return true;
        }
        int steps = pillarSteps;
        Vec3 anchor = editAnchor;
        clearEdit();
        pillarSteps = steps;
        editAnchor = anchor != null && bot.position().distanceToSqr(anchor) <= 4 ? anchor : bot.position();
        pillarFoot = feet.immutable();
        pillarUntil = bot.tickCount + PILLAR_TIMEOUT;
        bot.getNavigation().stop();
        bot.getJumpControl().jump();
        return true;
    }

    private void tickPillar(ServerLevel level) {
        int now = bot.tickCount;
        BlockPos foot = pillarFoot;
        bot.getNavigation().stop();
        if (now > pillarUntil) {
            log(level, "pillar 失败：起跳超时，放弃并加大侧向绕行", foot);
            failEdit(level);
            return;
        }
        // 跳到最高点附近、下坠前把方块垫到脚下。
        if (!bot.onGround() && bot.getY() >= foot.getY() + 1 && bot.getDeltaMovement().y <= 0) {
            String deny = placeDenyReason(level, foot);
            if (deny != null) {
                log(level, "pillar 失败：" + deny, foot);
                failEdit(level);
                return;
            }
            if (!place(level, foot)) {
                log(level, "pillar 失败：" + (hasPlaceable(level) ? "方块放置失败" : "快捷栏没有可用方块")
                        + "，放弃并加大侧向绕行", foot);
                failEdit(level);
                return;
            }
            pillarSteps++;
            log(level, "pillar 垫脚成功", foot);
            pillarFoot = null;
            plannedGoal = null;
            stuckTicks = 0;
            stage = 0;
            lastPos = bot.position();
            sampleAt = now;
            // 落地后由下一次 route/createPath 接管。
        }
    }

    private boolean arrived(BlockPos pos) {
        return bot.blockPosition().equals(pos);
    }

    private BlockPos footing(ServerLevel level, BlockPos ref) {
        if (!TeamDeathmatch.insideMap(bot.map, ref) || !level.hasChunkAt(ref)) return null;
        for (int dy = 0; dy <= 4; dy++) {
            if (TeamDeathmatch.safe(level, ref.above(dy))) return ref.above(dy);
            if (dy != 0 && TeamDeathmatch.safe(level, ref.below(dy))) return ref.below(dy);
        }
        return null;
    }

    private boolean follow(Path path, double speed) {
        return path != null && path.canReach() && !arrived(path.getTarget()) && bot.getNavigation().moveTo(path, speed);
    }

    private boolean via(ServerLevel level, BlockPos p, double speed) {
        BlockPos stand = footing(level, p);
        return stand != null && !arrived(stand) && follow(bot.getNavigation().createPath(stand, 0), speed);
    }

    private boolean approach(ServerLevel level, Path path, double speed) {
        if (follow(path, speed)) return true;
        if (path == null || stage != 0 || path.getEndNode() == null) return false;
        // 不完整的路径只能用来接近障碍，且终点必须有落脚点并确实缩短距离。
        var end = path.getEndNode();
        var pos = new BlockPos(end.x, end.y, end.z);
        double current = goal.distToCenterSqr(bot.getX(), bot.getY(), bot.getZ());
        return !arrived(pos) && pos.distSqr(goal) + 4 < current && TeamDeathmatch.safe(level, pos)
                && bot.getNavigation().moveTo(path, speed);
    }

    private boolean route(ServerLevel level, double speed, GameMap.ObjectiveArea area) {
        double dx = goal.getX() + .5 - bot.getX(), dz = goal.getZ() + .5 - bot.getZ();
        double distance = Math.hypot(dx, dz);
        if (assault && follow(paths.plan(level, goal), speed)) return true;
        if (area != null && goal.distToCenterSqr(bot.getX(), bot.getY(), bot.getZ()) <= 18 * 18) {
            var targets = new LinkedHashSet<BlockPos>();
            var center = area.bounds().getCenter();
            int x = goal.getX(), z = goal.getZ();
            for (int offset : new int[]{0, -2, 2, -4, 4, -8, 8}) {
                addEntry(level, area, targets, x + offset, z);
                addEntry(level, area, targets, x, z + offset);
            }
            addEntry(level, area, targets, Mth.floor(center.x), Mth.floor(center.z));
            for (int px : new int[]{area.minX(), area.maxX()}) {
                for (int pz : new int[]{area.minZ(), area.maxZ()}) addEntry(level, area, targets, px, pz);
            }
            if (!targets.isEmpty() && approach(level, bot.getNavigation().createPath(targets, 0), speed)) return true;
        }
        if (distance <= 16) {
            BlockPos stand = footing(level, goal);
            return stand != null && !arrived(stand) && approach(level, bot.getNavigation().createPath(stand, 0), speed);
        }
        double scale = 15 / distance;
        // 远处目标先走到同一楼层的可达落脚点，不爬到整列最高处。
        for (int step : new int[]{15, 10, 6}) {
            double factor = scale * step / 15;
            if (via(level, BlockPos.containing(bot.getX() + dx * factor, bot.getY(), bot.getZ() + dz * factor), speed)) return true;
        }
        return false;
    }

    private void addEntry(ServerLevel level, GameMap.ObjectiveArea area, LinkedHashSet<BlockPos> targets, int x, int z) {
        for (int dy : new int[]{0, 1, -1, 2, -2, 3, -3, 4, -4}) {
            var pos = new BlockPos(x, goal.getY() + dy, z);
            if (area.contains(pos) && pos.distToCenterSqr(bot.getX(), bot.getY(), bot.getZ()) <= 23 * 23
                    && TeamDeathmatch.safe(level, pos)) {
                targets.add(pos);
                break;
            }
        }
    }

    private Direction forward() {
        double dx = goal.getX() + .5 - bot.getX(), dz = goal.getZ() + .5 - bot.getZ();
        var path = bot.getNavigation().getPath();
        if (path != null && !path.isDone()) {
            var node = path.getNextNodePos();
            double nx = node.getX() + .5 - bot.getX(), nz = node.getZ() + .5 - bot.getZ();
            if (nx * nx + nz * nz > .16) { dx = nx; dz = nz; }
        }
        return Math.abs(dx) > Math.abs(dz) ? (dx >= 0 ? Direction.EAST : Direction.WEST)
                : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
    }

    private void openPassage(ServerLevel level, Direction facing) {
        for (BlockPos pos : new BlockPos[]{bot.blockPosition().relative(facing), bot.blockPosition()}) {
            openAt(level, pos);
        }
    }

    private void openAt(ServerLevel level, BlockPos pos) {
            if (!TeamDeathmatch.insideMap(bot.map, pos) || !level.hasChunkAt(pos) || !level.getWorldBorder().isWithinBounds(pos)) return;
            var state = level.getBlockState(pos);
            if (state.is(BlockTags.WOODEN_DOORS) && state.getBlock() instanceof DoorBlock door && !door.isOpen(state)) {
                door.setOpen(bot, level, state, pos, true);
            } else if (assault && state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN)) {
                // 攻防可走栅栏门，团队竞技仅开木门；两种模式都不跨实体栅栏。
                level.setBlock(pos, state.setValue(FenceGateBlock.OPEN, true), Block.UPDATE_ALL);
            }
    }

    private void recover(ServerLevel level, double speed, boolean attackingObjective) {
        int now = bot.tickCount;
        if (assault) {
            if (stage >= 5) { abandon(level); return; }
            var path = bot.getNavigation().getPath();
            paths.avoid(path != null && !path.isDone() ? path.getNextNodePos() : bot.blockPosition().relative(forward()));
            if (stage == 2) {
                stage++;
                bot.getNavigation().stop();
                plannedGoal = goal;
                recoverAt = now + 32;
                route(level,speed,editObjective);
                return;
            }
        }
        recoverAt = now + (assault ? 32 : 50);
        Direction forward = forward(), left = forward.getCounterClockWise();
        BlockPos feet = bot.blockPosition();
        boolean wide = now < wideDetourUntil;
        switch (stage++) {
            case 0 -> {
                log(level, "卡住，尝试跳跃或侧移", null);
                openPassage(level, forward);
                var step = Vec3.atCenterOf(feet.relative(forward));
                // 仅短距离跳向障碍，后续仍由正常导航接管。
                if (bot.onGround() && TeamDeathmatch.insideMap(bot.map, feet.relative(forward))
                        && level.hasChunkAt(feet.relative(forward)) && level.getWorldBorder().isWithinBounds(feet.relative(forward))) {
                    bot.getNavigation().stop();
                    bot.getJumpControl().jump();
                    bot.getMoveControl().setWantedPosition(step.x, feet.getY(), step.z, speed);
                }
            }
            case 1 -> {
                log(level, wide ? "挖掘/垫脚失败后加大侧向绕行" : "尝试绕路", null);
                bot.getNavigation().stop();
                // 破障失败或超限后侧向扩大到 4~6 格重新 createPath。
                int[] sides = wide ? new int[]{4, 5, 6, -4, -5, -6} : new int[]{2, -2, 3, -3};
                int ahead = wide ? 4 : 3;
                for (int side : sides) {
                    BlockPos p = feet.relative(left, side);
                    if (via(level, p.relative(forward, ahead), speed) || via(level, p, speed)) break;
                }
            }
            case 2, 3 -> {
                bot.getNavigation().stop();
                int side = stage == 3 ? 1 : -1;
                BlockPos base = goal.distToCenterSqr(bot.getX(), bot.getY(), bot.getZ()) <= 17 * 17 ? goal : feet.relative(forward, 10);
                int[] distances = wide ? new int[]{6, 5, 4} : new int[]{3, 2, 4};
                for (int d : distances) {
                    if (via(level, base.relative(left, side * d), speed)) break;
                }
            }
            case 4 -> {
                bot.getNavigation().stop();
                if (wide) {
                    log(level, "上一轮破障失败，跳过重复尝试并继续侧向绕行", null);
                    plannedGoal = null;
                    stage = 5;
                    recoverAt = now + 20;
                    return;
                }
                boolean handled = tryObstacle(level, feet, forward);
                if (wideDetourUntil > now && !isEditing()) {
                    // tryObstacle 内的失败处理已经进入加大侧向绕行阶段，保留它的进度。
                    return;
                }
                if (handled) log(level, "尝试受限破障或垫脚", null);
                plannedGoal = null;
                stuckTicks = 0;
                lastPos = bot.position();
                sampleAt = now;
                // 下次检查重新规划，给刚打开的通道一次机会；挖掘/垫脚时由 tickEdits 接管。
                stage = 5;
            }
            default -> {
                log(level, "放弃当前路线", null);
                bot.getNavigation().stop();
                if (!attackingObjective) {
                    if (!"巡逻".equals(intent)) {
                        ignoredIntent = intent;
                        ignoredUntil = now + 100;
                    }
                    nextPatrol = null;
                } else {
                    // 胜利目标不更换，只另选一条接近路线。
                    int span = wide ? 6 : 5;
                    int side = bot.getRandom().nextBoolean() ? span : -span;
                    if (!via(level, feet.relative(left, side).relative(forward, 2), speed)) {
                        via(level, feet.relative(left, -side).relative(forward, 2), speed);
                    }
                }
                stage = 1;
                stuckTicks = 0;
                lastPos = bot.position();
                sampleAt = now;
                plannedGoal = null;
            }
        }
    }

    private boolean canEdit(ServerLevel level, BlockPos pos) {
        var room = RoomManager.at(level.dimension());
        if (room == null || room.state != MatchRoom.State.READY || room.phase() != GamePhase.RUNNING
                || !level.getGameRules().getBoolean(net.minecraft.world.level.GameRules.RULE_MOBGRIEFING)
                || level.isOutsideBuildHeight(pos) || !level.hasChunkAt(pos)
                || !TeamDeathmatch.insideMap(bot.map, pos) || !level.getWorldBorder().isWithinBounds(pos)) return false;
        // 拟修改的位置、人机脚底或身体压到保护范围，都不施工。
        var protection = AssaultObjective.at(level);
        return protection == null || (!protection.contains(pos)
                && !protection.bounds().intersects(bot.getBoundingBox().expandTowards(0, -0.01, 0)));
    }

    private String placeDenyReason(ServerLevel level, BlockPos pos) {
        if (!bot.map.botCanPlaceBlocks) return "地图禁止放置方块";
        if (!canEdit(level, pos)) {
            var protection = AssaultObjective.at(level);
            if (protection != null && (protection.contains(pos)
                    || protection.bounds().intersects(bot.getBoundingBox().expandTowards(0, -0.01, 0)))) {
                return "保护区内禁止改方块";
            }
            return "房间状态或地图规则不允许放置方块";
        }
        if (!level.isEmptyBlock(pos)) return "目标位置被占用";
        if (!level.getFluidState(pos).isEmpty()) return "目标位置有液体";
        if (!level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)) return "脚下没有可放置面";
        if (!level.getEntities(bot, new AABB(pos), e -> !e.isSpectator()).isEmpty()) return "目标位置有实体";
        return null;
    }

    private boolean allowedBuildingBlock(BlockState state) {
        Block block = state.getBlock();
        if (state.isAir() || state.hasBlockEntity() || block instanceof LiquidBlock) return false;
        return !state.is(Blocks.BEDROCK) && !state.is(Blocks.BARRIER) && !state.is(Blocks.COMMAND_BLOCK)
                && !state.is(Blocks.REPEATING_COMMAND_BLOCK) && !state.is(Blocks.CHAIN_COMMAND_BLOCK)
                && !state.is(Blocks.STRUCTURE_BLOCK) && !state.is(Blocks.STRUCTURE_VOID)
                && !state.is(Blocks.JIGSAW) && !state.is(Blocks.END_PORTAL_FRAME)
                && !state.is(Blocks.END_PORTAL) && !state.is(Blocks.NETHER_PORTAL)
                && !state.is(BlockTags.WITHER_IMMUNE);
    }

    private boolean hasPlaceable(ServerLevel level) {
        var hotbar = bot.botHotbar();
        for (int i = 0; i < hotbar.size(); i++) {
            ItemStack stack = hotbar.get(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem item)) continue;
            if (allowedBuildingBlock(item.getBlock().defaultBlockState())) return true;
        }
        return false;
    }

    /** 按快捷栏里第一个可用方块放置并扣减数量；没有可用方块时返回 false。 */
    private boolean place(ServerLevel level, BlockPos pos) {
        if (!bot.map.botCanPlaceBlocks || bot.tickCount < editAt || placeDenyReason(level, pos) != null) return false;
        var hotbar = bot.botHotbar();
        for (int i = 0; i < hotbar.size(); i++) {
            ItemStack stack = hotbar.get(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem item)) continue;
            BlockState state = item.getBlock().defaultBlockState();
            if (!allowedBuildingBlock(state) || !state.isCollisionShapeFullBlock(level, pos)) continue;
            // 只写当前比赛副本；方块随副本重置清掉，不改源地图。
            if (!level.setBlock(pos, state, Block.UPDATE_ALL)) return false;
            stack.shrink(1);
            if (stack.isEmpty()) hotbar.set(i, ItemStack.EMPTY);
            editAt = bot.tickCount + 140;
            return true;
        }
        return false;
    }

    private boolean hasBlockingTunnel(ServerLevel level, BlockPos feet, Direction forward) {
        for (int depth = 1; depth <= DIG_MAX_DEPTH; depth++) {
            BlockPos base = feet.relative(forward, depth);
            for (int dy = 0; dy <= 1; dy++) {
                BlockPos pos = base.above(dy);
                if (level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) continue;
                return true;
            }
        }
        return false;
    }

    private boolean tryObstacle(ServerLevel level, BlockPos feet, Direction forward) {
        if (bot.tickCount < editAt || !bot.onGround()) return false;
        BlockPos front = feet.relative(forward);
        if (bot.map.botCanPlaceBlocks) {
            // 一格宽、一格深的沟，另一侧必须有可以站的落脚点。
            if (level.isEmptyBlock(front) && level.isEmptyBlock(front.above()) && TeamDeathmatch.safe(level, front.relative(forward))) {
                String deny = placeDenyReason(level, front.below());
                if (deny == null && place(level, front.below())) return true;
                if (deny != null && !deny.equals("目标位置被占用") && !deny.equals("目标位置有液体")) {
                    log(level, "放置被拒绝：" + deny, front.below());
                }
            }
            // 两格高的台阶：原地跳起并在脚下垫一格，再由原版导航跨上去。
            if (TeamDeathmatch.safe(level, front.above(2)) && !level.isEmptyBlock(front)
                    && level.getBlockState(front).isFaceSturdy(level, front, Direction.UP)
                    && level.isEmptyBlock(feet.above(2))) {
                if (startPillar(level, feet)) return true;
            }
        }
        if (!bot.map.botCanBreakBlocks) return false;
        // 普通墙改为逐 tick 受限挖掘（脚+头两格高、最多 1~2 格厚）。
        if (!hasBlockingTunnel(level, feet, forward)) return false;
        startDig(level, feet, forward);
        return true;
    }

    private void log(ServerLevel level, String action, BlockPos pos) {
        int now = bot.tickCount;
        int x = pos == null ? bot.getBlockX() : pos.getX();
        int y = pos == null ? bot.getBlockY() : pos.getY();
        int z = pos == null ? bot.getBlockZ() : pos.getZ();
        // 同一动作同一坐标 3 秒内只记一次，避免多人机/连续 tick 刷屏。
        if (action.equals(logKey) && x == logPosX && y == logPosY && z == logPosZ
                && now - logAt < 60) return;
        logKey = action;
        logAt = now;
        logPosX = x;
        logPosY = y;
        logPosZ = z;
        BattleRoyaleMod.LOGGER.debug("[BR-BOT-NAV] {} bot={} pos={},{},{} {}", level.dimension().location(),
                bot.getId(), x, y, z, action);
    }
}
