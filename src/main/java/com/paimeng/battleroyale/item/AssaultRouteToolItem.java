package com.paimeng.battleroyale.item;

import com.paimeng.battleroyale.map.EditWorldManager;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.map.GameMap.AssaultRoute;
import com.paimeng.battleroyale.map.GameMap.RoutePoint;
import com.paimeng.battleroyale.map.MapEditSession;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/** 只编辑当前管理员的地图草稿，不改预览世界或正在使用的房间。 */
public final class AssaultRouteToolItem extends Item {
    public AssaultRouteToolItem() { super(new Properties().stacksTo(1)); }

    @Override
    public void appendHoverText(ItemStack stack, Level level, List<Component> tooltip, TooltipFlag flag) {
        for (int i = 1; i <= 4; i++) {
            tooltip.add(Component.translatable("item.battleroyale.assault_route_tool.help" + i));
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        var stack = player.getItemInHand(hand);
        if (player.isSpectator()) return InteractionResultHolder.pass(stack);
        if (player instanceof ServerPlayer serverPlayer) {
            if (player.isShiftKeyDown()) rightClick(serverPlayer, null);
            else preview(serverPlayer);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }

    void rightClick(ServerPlayer player, BlockPos floor) {
        GameMap map = draft(player);
        if (map == null) return;
        if (player.isShiftKeyDown()) {
            if (map.drawingAssaultRouteId == 0) tell(player, "没有正在绘制的路线。右键地面开始新路线。");
            else {
                tell(player, "已结束路线 #" + map.drawingAssaultRouteId + "。右键地面绘制下一条，或保存地图。");
                map.drawingAssaultRouteId = 0;
            }
            return;
        }
        if (floor == null) return;
        BlockPos pos = floor.above(); // 记录脚的位置，不把地面方块本身当导航目标。
        if (player.serverLevel().isOutsideBuildHeight(pos)) {
            tell(player, "这个落脚点超出世界高度，请换一个方块。");
            return;
        }
        int index = activeIndex(map);
        if (index < 0 && map.assaultRoutes.size() >= GameMap.MAX_ASSAULT_ROUTES) {
            tell(player, "路线数量已达上限 " + GameMap.MAX_ASSAULT_ROUTES + " 条。");
            return;
        }
        var route = index < 0 ? new AssaultRoute(nextId(map), List.of()) : map.assaultRoutes.get(index);
        var points = new ArrayList<>(route.points());
        if (points.size() >= GameMap.MAX_ASSAULT_ROUTE_POINTS) {
            tell(player, "这条路线的点数已达上限。潜行右键结束后可另画一条。");
            return;
        }
        var point = new RoutePoint(pos.getX(), pos.getY(), pos.getZ());
        if (!points.isEmpty() && point.equals(points.get(points.size() - 1))) return;
        points.add(point);
        route = new AssaultRoute(route.id(), points);
        if (index < 0) map.assaultRoutes.add(route);
        else map.assaultRoutes.set(index, route);
        map.drawingAssaultRouteId = route.id();
        map.assaultRoutesEdited = true;
        player.serverLevel().sendParticles(player, color(route.id(), 1.4f), false,
                pos.getX() + .5, pos.getY() + .25, pos.getZ() + .5, 5, .08, .05, .08, 0);
        tell(player, "路线 #" + route.id() + " · 第 " + points.size() + " 点：" + pos.toShortString());
    }

    void leftClick(ServerPlayer player) {
        GameMap map = draft(player);
        if (map == null) return;
        if (player.isShiftKeyDown()) {
            map.assaultRoutes.clear();
            map.assaultRoutesEdited = true;
            map.drawingAssaultRouteId = 0;
            tell(player, "草稿中的进攻路线已全部清空，请保存地图以生效。");
            return;
        }
        int index = activeIndex(map);
        if (index < 0) {
            tell(player, "没有正在绘制的路线。左键只能撤销当前路线的最后一点。");
            return;
        }
        var route = map.assaultRoutes.get(index);
        int remaining = route.points().size() - 1;
        if (remaining == 0) {
            map.assaultRoutes.remove(index);
            map.drawingAssaultRouteId = 0;
        } else {
            map.assaultRoutes.set(index, new AssaultRoute(route.id(), route.points().subList(0, remaining)));
        }
        map.assaultRoutesEdited = true;
        tell(player, "已撤销路线 #" + route.id() + " 的最后一点，剩余 " + remaining + " 点。");
    }

    private void preview(ServerPlayer player) {
        GameMap map = draft(player);
        if (map == null) return;
        player.getCooldowns().addCooldown(this, 20);
        if (map.assaultRoutes.isEmpty()) {
            tell(player, "尚未绘制进攻路线，人机将按原有方式进攻。");
            return;
        }
        player.sendSystemMessage(Component.literal("攻防路线：" + map.assaultRoutes.size() + " 条；下方坐标按起点 → 终点显示。"));
        int remaining = 192;
        for (var route : map.assaultRoutes) {
            var points = route.points();
            int rgb = routeColor(route.id());
            player.sendSystemMessage(Component.literal("#" + route.id() + (map.drawingAssaultRouteId == route.id() ? "（绘制中）" : "")
                    + " · " + points.size() + " 点 · " + points.get(0).pos().toShortString()
                    + " → " + points.get(points.size() - 1).pos().toShortString()).withStyle(style -> style.withColor(rgb)));
            var dust = color(route.id(), 1.25f);
            for (var point : points) {
                Vec3 p = Vec3.atBottomCenterOf(point.pos()).add(0, .25, 0);
                if (remaining == 0 || p.distanceToSqr(player.position()) > 40 * 40) continue;
                player.serverLevel().sendParticles(player, dust, false, p.x, p.y, p.z, 6, .08, .12, .08, 0);
                remaining--;
            }
        }
    }

    private static int routeColor(int id) { return Mth.hsvToRgb((id % 97 * .618034f) % 1, .72f, 1); }

    private static DustParticleOptions color(int id, float scale) {
        int rgb = routeColor(id);
        return new DustParticleOptions(new Vector3f((rgb >> 16 & 255) / 255f, (rgb >> 8 & 255) / 255f,
                (rgb & 255) / 255f), scale);
    }

    private static int activeIndex(GameMap map) {
        for (int i = 0; i < map.assaultRoutes.size(); i++) {
            if (map.assaultRoutes.get(i).id() == map.drawingAssaultRouteId) return i;
        }
        return -1;
    }

    private static int nextId(GameMap map) {
        for (int i = 1; i <= GameMap.MAX_ASSAULT_ROUTES; i++) {
            int candidate = i;
            if (map.assaultRoutes.stream().noneMatch(r -> r.id() == candidate)) return i;
        }
        throw new IllegalStateException("进攻路线编号已用尽");
    }

    private static GameMap draft(ServerPlayer player) {
        if (!player.hasPermissions(2) || !EditWorldManager.isEditWorld(player.level().dimension())) {
            tell(player, "请以地图管理员身份在地图编辑副本中使用路线工具。");
            return null;
        }
        GameMap map = MapEditSession.draftOf(player.getUUID());
        if (!map.isAssault()) {
            tell(player, "请先将地图玩法设为攻防并保存，再绘制进攻路线。");
            return null;
        }
        return map;
    }

    private static void tell(ServerPlayer player, String text) {
        player.displayClientMessage(Component.literal(text), true);
    }
}
