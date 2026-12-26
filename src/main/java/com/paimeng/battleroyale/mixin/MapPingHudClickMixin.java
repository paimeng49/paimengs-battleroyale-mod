package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.client.MapPingClient;
import com.paimeng.battleroyale.client.MapRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * [BR-MAP-PING] HUD 小地图左键点击 → 普通标点。
 *
 * <p>1.20.1 里游戏内（没打开任何 Screen）的鼠标入口是
 * {@code MouseHandler#onPress}：{@code Gui} 上并没有 mouseClicked 方法，
 * 所以钩在这里。xpos/ypos 是物理像素，先除以 GUI 缩放换算成和小地图
 * 绘制一致的同款缩放坐标（判定与 {@code MapHudRenderer} 的绘制圈完全一致：
 * 右上角 100x100、距边缘 8）。命中就换算世界坐标走 {@link MapPingClient}
 * （强制 WAYPOINT，与全屏地图同规则；非比赛维度由它自己的闸门拦截）。
 *
 * <p>不取消原调用：聊天 / 攻击路径各走各的，副作用为零；全屏地图打开时
 * screen 不为 null，本钩直接跳过，不会和界面自己的点击判定打架。
 */
@Mixin(MouseHandler.class)
public abstract class MapPingHudClickMixin {

    /** 与 MapHudRenderer / MapRenderer 保持一致：边长 100、距边缘 8。 */
    @Unique
    private static final int battleroyale$mapSize = 100;
    @Unique
    private static final int battleroyale$mapEdge = 8;

    @Inject(method = "onPress", at = @At("HEAD"))
    private void battleroyale$onMinimapClick(long window, int button, int action, int mods,
                                             CallbackInfo ci) {
        if (button != 0 || action != 1) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        // 只在"游戏内 HUD 正在显示小地图"的同款条件下响应：没开界面、有玩家、GUI 未隐藏。
        if (client.screen != null || client.player == null || client.options.hideGui) {
            return;
        }
        double scale = client.getWindow().getGuiScale();
        if (!(scale > 0.0)) {
            return;
        }
        // mixin 与目标类只在运行期合并，编译期经 (Object) 转回 MouseHandler 再调其公开方法。
        MouseHandler self = (MouseHandler) (Object) this;
        double mouseX = self.xpos() / scale;
        double mouseY = self.ypos() / scale;
        int left = client.getWindow().getGuiScaledWidth() - battleroyale$mapSize - battleroyale$mapEdge;
        int top = battleroyale$mapEdge;
        if (mouseX < left || mouseX >= left + battleroyale$mapSize
                || mouseY < top || mouseY >= top + battleroyale$mapSize) {
            return;
        }
        double[] world = MapRenderer.hudScreenToWorld(mouseX, mouseY);
        if (world != null) {
            MapPingClient.sendAt(client, world[0], world[1]);
        }
    }
}
