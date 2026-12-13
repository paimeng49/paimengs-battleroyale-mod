package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.network.RedZoneSync;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

/**
 * [BR-REDZONE 模块三] 客户端这一侧的轰炸区缓存（只读，渲染层每帧取用）。
 *
 * <p>数据来源：{@code network.RedZoneSync} 的 S2C 包（回主线程后 apply）。
 * 消费方：{@code MapRenderer} 的红色圆环图层（HUD 小地图 + 全屏地图）。
 *
 * <p>三层防残留（与 ClientZoneState / ClientPingState 同款姿势）：
 * <ol>
 *   <li>收到 active=false 包 → 立刻清空；</li>
 *   <li>本地过期：按收包 tick + 剩余秒数自毁，服务端漏发最后一发 IDLE 也不会红圈焊死；
 *       另加 2 秒宽余容忍包序抖动；</li>
 *   <li>维度保险：{@link #tick} 每客户端 tick 比对当前维度，换维度（淘汰传送 /
 *       回大厅 / 退出世界）当场清空。</li>
 * </ol>
 */
public final class ClientRedZoneState {

    /** 包丢失容忍：本地时钟超过「剩余秒数 + 该宽余」才自清，防小包时序抖动闪圈。 */
    private static final int GRACE_TICKS = 40;

    private static volatile boolean active = false;
    private static volatile String dimensionId = "";
    private static volatile double centerX = 0.0;
    private static volatile double centerZ = 0.0;
    private static volatile double radius = 0.0;
    /** 收包当下 + 上报剩余秒数换算出的本地到期 tick。 */
    private static volatile long expireAtTick = 0L;

    private ClientRedZoneState() {
    }

    public static void apply(RedZoneSync.Payload payload, ClientLevel level) {
        if (payload == null || !payload.active()) {
            clear();
            return;
        }
        long now = level == null ? 0L : level.getGameTime();
        dimensionId = payload.dimensionId() == null ? "" : payload.dimensionId();
        centerX = payload.centerX();
        centerZ = payload.centerZ();
        radius = payload.radius();
        expireAtTick = now + (payload.remainingSeconds() + 2L) * 20L + GRACE_TICKS;
        active = true;
    }

    public static void clear() {
        active = false;
        dimensionId = "";
        centerX = 0.0;
        centerZ = 0.0;
        radius = 0.0;
        expireAtTick = 0L;
    }

    /** 每客户端 tick 调用（END_CLIENT_TICK）：本地过期 + 维度切换自清。 */
    public static void tick(ClientLevel level) {
        if (!active) {
            return;
        }
        long now = level == null ? Long.MAX_VALUE : level.getGameTime();
        if (now > expireAtTick) {
            clear();
            return;
        }
        ResourceKey<Level> key = level == null ? null : level.dimension();
        ResourceLocation value = key == null ? null : key.location();
        if (value == null || !dimensionId.equals(value.toString())) {
            clear();
        }
    }

    /** 当前维度是否该画红圈（渲染层入口闸）。 */
    public static boolean visibleIn(ResourceKey<Level> worldKey) {
        if (!active || worldKey == null) {
            return false;
        }
        ResourceLocation value = worldKey.location();
        return value != null && dimensionId.equals(value.toString());
    }

    public static boolean isActive() {
        return active;
    }

    public static double centerX() {
        return centerX;
    }

    public static double centerZ() {
        return centerZ;
    }

    public static double radius() {
        return radius;
    }
}
