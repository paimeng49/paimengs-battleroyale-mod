package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.network.AirdropSync;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [BR-AIRDROP-MARK] 空投落点标记的客户端缓存（60 秒自毁）。
 *
 * <p>数据源只有一个：S2C {@code battleroyale:airdrop_marker} 包。ADD 时记录
 * <b>收到瞬间的客户端世界 tick</b>，此后每个客户端 tick 检查一次，
 * 年龄超过 {@link #TTL_TICKS}（60 秒 = 1200 tick）直接清空——不再渲染，
 * 也不需要服务端再发撤回包。服务端提前撤标（箱子被舔光销毁）与对局结束
 * 全清走 REMOVE / CLEAR 两条指令。
 *
 * <p>维度隔离：标记绑定收到包时所在的维度；维度一切换（回大厅、重开对局）
 * 立即全清，绝不把上一张地图的落点带进下一局。断线（DISCONNECT 钩子）同样全清。
 *
 * <p>线程模型：apply / tick / markers 全部只在客户端主线程执行
 * （收包经 client.execute 回主线程），渲染读取与写入同线程，无需同步。
 */
@Environment(EnvType.CLIENT)
public final class ClientAirdropState {

    /** 锚定时长：60 秒 = 1200 客户端 tick（需求口径）。 */
    public static final long TTL_TICKS = 1200L;

    /** 一个落点标记：世界 X/Z + 收到包瞬间的世界 tick。 */
    public record Marker(double x, double z, long receivedAtTick, long receivedAtNanos) {
        boolean expired(long now) {
            return now - receivedAtNanos >= 60_000_000_000L;
        }
    }

    /** id → 标记；只在主线程读写。 */
    private static final Map<Integer, Marker> MARKERS = new LinkedHashMap<>();
    private static final Collection<Marker> VIEW = Collections.unmodifiableCollection(MARKERS.values());
    /** 这批标记绑定到的维度；维度不符即视为旧对局残留。 */
    private static ResourceKey<Level> boundDimension = null;

    private ClientAirdropState() {
    }

    /**
     * 主线程应用一条落点指令（网络包已在 client.execute 里回主线程）。
     *
     * @param dimension 收包瞬间客户端所在维度（null = 不在任何世界，直接忽略）
     * @param gameTime  收包瞬间客户端世界的 gameTime（自毁计时起点）
     */
    public static void apply(AirdropSync.Payload payload, ResourceKey<Level> dimension, long gameTime) {
        if (payload == null) {
            return;
        }
        if (payload.action() == AirdropSync.ACTION_CLEAR) {
            clear();
            return;
        }
        if (dimension == null) {
            return; // 还在世界外（重生屏 / 换维度途中）：这条指令无处锚定，丢弃
        }
        if (!dimension.equals(boundDimension)) {
            // 跨维度的 ADD/REMOVE 一律先清旧账：标记从不跨图存活
            clear();
            boundDimension = dimension;
        }
        if (payload.action() == AirdropSync.ACTION_ADD) {
            if (!Double.isFinite(payload.x()) || !Double.isFinite(payload.z())) {
                return;
            }
            MARKERS.put(payload.id(), new Marker(payload.x(), payload.z(), gameTime, System.nanoTime()));
        } else if (payload.action() == AirdropSync.ACTION_REMOVE) {
            MARKERS.remove(payload.id());
        }
    }

    /**
     * 每个客户端 tick 检查一次：
     * 维度变了全清；年龄超过 {@value #TTL_TICKS} tick 的标记就地摘除；
     * gameTime 回卷（世界被换掉但维度恰好相同，如重开对局）同样全清。
     */
    public static void tick(Minecraft client) {
        if (client == null || client.level == null) {
            clear();
            return;
        }
        if (MARKERS.isEmpty()) {
            return;
        }
        if (!client.level.dimension().equals(boundDimension)) {
            clear();
            return;
        }
        long now = System.nanoTime(), gameTime = client.level.getGameTime();
        Iterator<Marker> it = MARKERS.values().iterator();
        while (it.hasNext()) {
            Marker marker = it.next();
            if (marker.expired(now) || gameTime < marker.receivedAtTick()) {
                it.remove();
            }
        }
    }

    /** 主线程只读视图，不复制列表；绘制时再检查一次实时时限。 */
    public static Collection<Marker> markers() {
        Minecraft client = Minecraft.getInstance();
        return client.level != null && client.level.dimension().equals(boundDimension) ? VIEW : List.of();
    }

    public static void clear() {
        MARKERS.clear();
        boundDimension = null;
    }
}
