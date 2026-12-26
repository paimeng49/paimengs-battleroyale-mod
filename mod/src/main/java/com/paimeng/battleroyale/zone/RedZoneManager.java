package com.paimeng.battleroyale.zone;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.entity.BombEntity;
import com.paimeng.battleroyale.entity.ModEntities;
import com.paimeng.battleroyale.game.GameManager;
import com.paimeng.battleroyale.game.GameRules;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.network.RedZoneSync;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * [BR-REDZONE 模块二 + 模块四] 轰炸区（Red Zone）服务端管理器。
 *
 * <p>与毒圈同款「每游戏维度一份运行时」：一局多张地图并跑时各自的轰炸区互不串门。
 * RUNNING 阶段由主类挂 {@link #start}，离开 RUNNING（结算 / 强停）挂 {@link #stop}。
 *
 * <p>节奏（读地图 GUI 配置，见 {@link GameMap#redZoneIntervalSeconds}）：
 * 每 {@code redZoneIntervalSeconds} 秒触发一轮轰炸；一轮持续 30 秒
 * （{@value #ACTIVE_TICKS} tick），期间每 20 tick 在圆内均匀撒 2~3 枚炸弹实体
 * （{@link BombEntity}，高空坠落、落地爆炸、不破坏地形）。
 *
 * <p>选点（需求模块二 2：权重生成）：
 * <ul>
 *   <li>70% 概率圆心落在<b>当前白圈</b>（安全区）圆盘内（均匀圆盘采样）；</li>
 *   <li>30% 概率圆心落在白圈外、但仍在地图选区内；</li>
 *   <li>两种采样都复用 {@link ZonePlanner} 的<b>弱排水</b>判定
 *       （{@link ZonePlanner#waterFraction}，只查异步预生成的底图网格，
 *       主线程零方块遍历）：水域占比超红线就重摇，最多 {@link ZonePlanner#MAX_SAMPLES} 次，
 *       全不合格取水域最低的那个——轰炸区圆心绝不落水里（除非整图都是水）。</li>
 * </ul>
 *
 * <p>轰炸区半径按选区短边钳制（小图容不下 150 格半径时自动缩到放得下），
 * 选区小到连钳制后的半径都放不下时圆心退化为选区中心（此时“在选区内”优先于“整圆在界内”）。
 */
public final class RedZoneManager {

    public static RedZoneManager current() { return RoomManager.service(RedZoneManager.class, RedZoneManager::new); }

    /** 一轮轰炸持续 30 秒（需求模块二 4 / 模块四 1）。 */
    public static final int ACTIVE_SECONDS = 30;
    public static final int ACTIVE_TICKS = ACTIVE_SECONDS * GameRules.TICKS_PER_SECOND;

    /**
     * [r264 和平模式修复] 轰炸区专用伤害类型 {@code battleroyale:red_zone_blast}
     * （数据文件 {@code data/battleroyale/damage_type/red_zone_blast.json}，
     * {@code "scaling": "never"}）。
     *
     * <p>为什么不能继续用原版爆炸伤害类型：1.20.1 的 {@code Player#hurt} 开头有一段按难度
     * 缩放伤害的逻辑——伤害类型若 {@code isScaledWithDifficulty()}，
     * <b>和平模式把伤害直接置 0 并 return false</b>，简单模式还会砍半。原版
     * {@code minecraft:explosion} 恰好是 {@code "scaling": "always"}，于是服务器开和平
     * （大逃杀服常见配置）时轰炸区只剩声光与击退、一点血不掉。
     *
     * <p>这里改用不随难度缩放的同款爆炸伤害类型（{@code message_id = "explosion"}，
     * 死亡提示文案与原版爆炸一致），并塞进 {@code minecraft:is_explosion} 标签
     * （见 {@code data/minecraft/tags/damage_type/is_explosion.json}），
     * 爆炸保护附魔、护甲减免等判定与原版爆炸完全等价。
     */
    public static final ResourceKey<DamageType> BLAST_DAMAGE =
            ResourceKey.create(Registries.DAMAGE_TYPE,
                    new ResourceLocation(BattleRoyaleMod.MOD_ID, "red_zone_blast"));

    /** 轰炸进行中的炸弹波次间隔（需求：每 20 tick 一轮）。 */
    public static final int BOMB_WAVE_TICKS = 20;

    /** 白圈内外权重：70% 圈内 / 30% 圈外（需求模块二 2）。 */
    private static final int INSIDE_WHITE_PERCENT = 70;

    /** 炸弹波次单轮数量区间 [2, 3]（需求模块四 1）。 */
    private static final int MIN_BOMBS_PER_WAVE = 2;
    private static final int MAX_BOMBS_PER_WAVE = 3;

    /** 每维度一份；只在服务端主线程读写。 */
    private final Map<ResourceKey<Level>, RedZoneRuntime> runtimes = new LinkedHashMap<>();

    /** 与 ZoneManager 同款共用随机源姿势（主线程使用）。 */
    private final Random random = new Random();

    // ----------------------------------------------------------------
    // [r245] 爆炸点位标记：淘汰播报判「死于轰炸区」的唯一依据。
    // 炸弹走 Level.explode(null, ...)，伤害源没有可归因实体，事后无从区分
    // 轰炸区炸弹与别的"无主爆炸"，所以引爆当场记下点位，KillFeed 反查。
    // ----------------------------------------------------------------

    /** 标记有效期（tick）：致死发生在引爆同 tick，留 1 秒纯量安全余量。 */
    private static final int BLAST_MARK_TTL_TICKS = 20;

    /** 反查匹配半径（格）：爆炸伤害半径约 5 格，放宽到 8 吃掉击飞位移误差。 */
    private static final double BLAST_MATCH_RADIUS = 8.0;

    /** 一次引爆：维度 + 点位 + 过期的游戏 tick。只在服务端主线程读写。 */
    private record BlastMark(ResourceKey<Level> dimension, double x, double y, double z,
                             long expiresAtGameTime) {
    }

    private final List<BlastMark> blastMarks = new ArrayList<>();

    private RedZoneManager() {
    }

    // ==================================================================
    // 生命周期（GameManager 进入 / 离开 RUNNING 时由主类调用）
    // ==================================================================

    public void start(MinecraftServer server) {
        stop(server);
        if (server == null) {
            return;
        }
        for (ServerLevel world : RoomManager.levels(server)) {
            ResourceKey<Level> key = world.dimension();
            if (!GameWorldManager.isGameWorld(key)) {
                continue;
            }
            GameMap map = GameWorldManager.mapForWorld(key);
            if (map == null || !hasMatchPlayer(world)) {
                continue;
            }
            RedZoneRuntime runtime = new RedZoneRuntime(map, key, random);
            runtimes.put(key, runtime);
            BattleRoyaleMod.LOGGER.info("[BR-REDZONE] 地图 {}（维度 {}）轰炸区启动：每 {} 秒一轮，"
                            + "半径 {} 米（钳后 {}），一轮持续 {} 秒",
                    map.mapId, key.location(), map.redZoneIntervalSeconds,
                    map.redZoneRadius, (int) runtime.requestedRadius(), ACTIVE_SECONDS);
        }
    }

    public void stop(MinecraftServer server) {
        blastMarks.clear();
        if (runtimes.isEmpty()) {
            return;
        }
        runtimes.clear();
        if (server != null) {
            RedZoneSync.broadcastIdleAll(server);   // 客户端红圈当场清空
        }
    }

    /** 维度里是否有本局名单上的玩家（与 ZoneManager 同口径：管理员单独进图不该被轰炸）。 */
    private static boolean hasMatchPlayer(ServerLevel world) {
        for (ServerPlayer player : world.getPlayers(p -> true)) {
            if (GameManager.current().isJoined(player.getGameProfile().getName())) {
                return true;
            }
        }
        return false;
    }

    // ==================================================================
    // 查询 / tick
    // ==================================================================

    public boolean anyActive() {
        return !runtimes.isEmpty();
    }

    public Collection<RedZoneRuntime> runtimes() {
        return runtimes.values();
    }

    /**
     * [r264] 取轰炸区爆炸的伤害源。自定义类型没进注册表（数据包异常 / 被别的包顶掉）时
     * 退回原版爆炸类型——那种情况下和平模式依旧不掉血，但至少不会炸出异常。
     */
    public static DamageSource blastSource(ServerLevel world) {
        if (world == null) {
            return null;
        }
        net.minecraft.core.Registry<DamageType> registry =
                world.registryAccess().registryOrThrow(Registries.DAMAGE_TYPE);
        Holder<DamageType> holder = registry.getHolder(BLAST_DAMAGE).orElse(null);
        if (holder == null) {
            // 兜底：自定义类型没进注册表（数据包异常 / 被别的包顶掉）就退回原版爆炸类型——
            // 那种情况下和平模式伤害仍会被抹平，但至少不抛异常、轰炸区照常有声光。
            holder = registry.getHolder(DamageTypes.EXPLOSION).orElse(null);
            if (holder == null) {
                return null;
            }
        }
        // 不带任何攻击者实体：与原先的 Level.explode(null, ...) 同口径，
        // 队友免伤 / 倒地免伤那几条按 source.getEntity() 判定的逻辑不受影响。
        return new DamageSource(holder);
    }

    /** {@link BombEntity} 引爆前调用：记下爆炸点位（含同 tick 顺带清掉过期标记）。 */
    public void markBlast(ServerLevel world, double x, double y, double z) {
        if (world == null) {
            return;
        }
        long now = world.getGameTime();
        blastMarks.removeIf(mark -> mark.expiresAtGameTime() <= now);
        blastMarks.add(new BlastMark(world.dimension(), x, y, z, now + BLAST_MARK_TTL_TICKS));
    }

    /**
     * 判定一次致死 / 击倒伤害是不是轰炸区炸弹：爆炸型伤害、伤害源没有任何可归因实体
     * （原版 TNT / 苦力怕的爆炸都带引燃者或本体），且死者位置在过去 1 秒内某条
     * 同维度爆炸标记的匹配半径里。三条同时成立才算，误判面压到最小。
     */
    public boolean isRedZoneBlast(ServerPlayer victim, DamageSource source) {
        if (victim == null || source == null || blastMarks.isEmpty()) {
            return false;
        }
        if ((!source.is(DamageTypes.EXPLOSION) && !source.is(BLAST_DAMAGE))
                || source.getEntity() != null || source.getDirectEntity() != null) {
            return false;
        }
        ResourceKey<Level> dim = victim.level().dimension();
        long now = victim.level().getGameTime();
        double r2 = BLAST_MATCH_RADIUS * BLAST_MATCH_RADIUS;
        for (BlastMark mark : blastMarks) {
            if (mark.expiresAtGameTime() <= now || !mark.dimension().equals(dim)) {
                continue;
            }
            if (victim.distanceToSqr(mark.x(), mark.y(), mark.z()) <= r2) {
                return true;
            }
        }
        return false;
    }

    /** 挂在 ServerTickEvents.END_SERVER_TICK 上（RUNNING 之外 runtimes 为空，零副作用）。 */
    public void tick(MinecraftServer server) {
        if (server == null || runtimes.isEmpty()) {
            return;
        }
        List<ServerLevel> finishedWorlds = new ArrayList<>();
        for (RedZoneRuntime runtime : runtimes.values()) {
            runtime.tick(server);
            if (runtime.demandIdleBroadcast) {
                runtime.demandIdleBroadcast = false;
                ServerLevel world = server.getLevel(runtime.dimension);
                if (world != null) {
                    finishedWorlds.add(world);
                }
            }
        }
        // 一轮轰炸结束：给该维度玩家补发一次 IDLE，红圈不用等 1 秒兜底包才消失。
        for (ServerLevel world : finishedWorlds) {
            RedZoneSync.broadcastIdle(world);
        }
    }

    // ==================================================================
    // 单维度轰炸区运行时
    // ==================================================================

    /**
     * 一台倒计时：等待 {@code intervalTicks} → 选点进入 30 秒轰炸（期间撒炸弹）→
     * 结束回到等待。{@link #snapshot()} 打包给 RedZoneSync 广播。
     */
    public static final class RedZoneRuntime {

        final String mapId;
        final String dimensionValue;
        final ResourceKey<Level> dimension;

        private final GameMap map;
        private final ZonePlanner.Bounds bounds;
        /** 地图配置的轰炸半径（已按选区短边钳制；配置原值见 GameMap.redZoneRadius）。 */
        private final double requestedRadius;
        private final int intervalTicks;

        /** 距下一次触发的已等待 tick 数（≥ intervalTicks 时触发一轮）。 */
        private int waitingTicks;
        /** &lt; 0 = 等待中；0..ACTIVE_TICKS-1 = 轰炸进行中（第几 tick）。 */
        private int activeTicks = -1;
        /** 轰炸进行中的波次计数（每 BOMB_WAVE_TICKS 撒一轮炸弹）。 */
        private int waveTicks;
        /** 当前轰炸圆心 / 半径（activeTicks >= 0 时有效）。 */
        private double centerX;
        private double centerZ;
        private double radius;

        private final Random random;

        /** 一轮轰炸刚结束时置位，外层 tick 补发一次 IDLE 后清零。 */
        boolean demandIdleBroadcast;

        RedZoneRuntime(GameMap map, ResourceKey<Level> dimension, Random random) {
            this.map = map;
            this.mapId = map.mapId == null ? "" : map.mapId;
            this.dimension = dimension;
            this.dimensionValue = dimension.location().toString();
            this.bounds = ZonePlanner.Bounds.of(map.minX, map.maxX, map.minZ, map.maxZ);
            this.requestedRadius = Math.max(8.0,
                    Math.min(map.redZoneRadius, this.bounds.shortSide() / 2.0));
            this.intervalTicks = Math.max(1, map.redZoneIntervalSeconds * GameRules.TICKS_PER_SECOND);
            this.random = random;
            // 开局不立刻炸：先等一个完整间隔，给玩家落地的时间。
            this.waitingTicks = 0;
        }

        // ----------------------------------------------------------------
        // 查询（同步层用）
        // ----------------------------------------------------------------

        public boolean active() {
            return activeTicks >= 0;
        }

        public String mapId() {
            return mapId;
        }

        public String dimensionValue() {
            return dimensionValue;
        }

        /** 跨包访问器（network.RedZoneSync 在别的包，字段是包私有）。 */
        public ResourceKey<Level> dimensionKey() {
            return dimension;
        }

        /** 钳制后的实际轰炸半径（跨包日志 / 渲染用）。 */
        public double requestedRadius() {
            return requestedRadius;
        }

        /** 剩余轰炸秒数（向上取整，30 → 1；非轰炸期 0）。 */
        public int remainingSeconds() {
            if (!active()) {
                return 0;
            }
            return (int) Math.ceil((ACTIVE_TICKS - activeTicks) / (double) GameRules.TICKS_PER_SECOND);
        }

        public double centerX() {
            return centerX;
        }

        public double centerZ() {
            return centerZ;
        }

        public double radius() {
            return radius;
        }

        // ----------------------------------------------------------------
        // 推进
        // ----------------------------------------------------------------

        void tick(MinecraftServer server) {
            if (active()) {
                activeTicks++;
                waveTicks++;
                if (waveTicks >= BOMB_WAVE_TICKS) {
                    waveTicks = 0;
                    spawnBombWave(server);
                }
                if (activeTicks >= ACTIVE_TICKS) {
                    activeTicks = -1;
                    waitingTicks = 0;
                    radius = 0.0;
                    demandIdleBroadcast = true;
                    BattleRoyaleMod.LOGGER.info("[BR-REDZONE] 地图 {} 一轮轰炸结束（{} 秒）",
                            mapId, ACTIVE_SECONDS);
                }
                return;
            }
            waitingTicks++;
            if (waitingTicks >= intervalTicks) {
                waitingTicks = 0;
                beginRound(server);
            }
        }

        /** 触发一轮轰炸：加权选点（白圈内 70% / 外 30%）+ 弱排水，然后立即撒第一波炸弹。 */
        private void beginRound(MinecraftServer server) {
            ZoneManager.ZoneRuntime zoneRuntime = ZoneManager.current().runtimeAt(dimension);
            ZoneSnapshot zone = zoneRuntime == null ? null : zoneRuntime.snapshot();
            double whiteX = zone == null ? bounds.centerX() : zone.whiteCenterX();
            double whiteZ = zone == null ? bounds.centerZ() : zone.whiteCenterZ();
            double whiteR = zone == null ? 0.0 : zone.whiteRadius();

            double[] point = pickCenter(whiteX, whiteZ, whiteR);
            centerX = point[0];
            centerZ = point[1];
            radius = requestedRadius;
            activeTicks = 0;
            waveTicks = BOMB_WAVE_TICKS;   // 触发瞬间就撒第一波，不等 1 秒
            // 立刻推一次快照：客户端红圈与轰炸开始同帧出现。
            RedZoneSync.broadcastActive(server, dimension);
            BattleRoyaleMod.LOGGER.info("[BR-REDZONE] 地图 {} 轰炸开始：圆心 ({}, {})，半径 {}，"
                            + "{} 秒；本轮圆心{}白圈内",
                    mapId, (int) centerX, (int) centerZ, (int) radius, ACTIVE_SECONDS,
                    Math.hypot(centerX - whiteX, centerZ - whiteZ) <= whiteR ? "在" : "在");
        }

        /**
         * 加权选点 + 弱排水（需求模块二 2/3）。
         * 返回 {@code [x, z]}。所有候选都在地图选区内（小图容不下整圆时钳到选区里，
         * 圆可以出界但圆心绝不跑出去——渲染和炸弹落点都在图内）。
         */
        private double[] pickCenter(double whiteX, double whiteZ, double whiteR) {
            double r = requestedRadius;
            // 可行域 = 选区内缩 r；放不下就退化为整个选区（圆心必须在图内，出界的圆可接受）。
            double loX = bounds.minX() + r, hiX = bounds.maxX() - r;
            double loZ = bounds.minZ() + r, hiZ = bounds.maxZ() - r;
            boolean fit = loX <= hiX && loZ <= hiZ;
            if (!fit) {
                loX = bounds.minX();
                hiX = bounds.maxX();
                loZ = bounds.minZ();
                hiZ = bounds.maxZ();
            }
            boolean inside = random.nextInt(100) < INSIDE_WHITE_PERCENT;

            double bestX = (loX + hiX) / 2.0;
            double bestZ = (loZ + hiZ) / 2.0;
            double bestWater = Double.MAX_VALUE;
            boolean hasBest = false;

            for (int attempt = 0; attempt < ZonePlanner.MAX_SAMPLES; attempt++) {
                double x;
                double z;
                if (inside && whiteR > 0.0) {
                    // 白圈内均匀圆盘采样（sqrt 防向圆心堆积），再夹回选区可行域。
                    double angle = random.nextDouble() * Math.PI * 2.0;
                    double offset = whiteR * Math.sqrt(random.nextDouble());
                    x = clamp(whiteX + Math.cos(angle) * offset, loX, hiX);
                    z = clamp(whiteZ + Math.sin(angle) * offset, loZ, hiZ);
                } else if (!inside && whiteR > 0.0) {
                    // 白圈外：在可行矩形里均匀摇，摇到圈内就重摇（下一行判定）。
                    x = loX + random.nextDouble() * (hiX - loX);
                    z = loZ + random.nextDouble() * (hiZ - loZ);
                    if (Math.hypot(x - whiteX, z - whiteZ) <= whiteR) {
                        continue;
                    }
                } else {
                    // 白圈还没摇出来（理论到不了）：直接可行域均匀采样。
                    x = loX + random.nextDouble() * (hiX - loX);
                    z = loZ + random.nextDouble() * (hiZ - loZ);
                }

                // 弱排水（复用 ZonePlanner 同一套水域网格与红线）。
                double water = ZonePlanner.waterFraction(map.baseImage, x, z, r);
                if (water <= ZonePlanner.WATER_LIMIT) {
                    return new double[]{x, z};
                }
                if (!hasBest || water < bestWater) {
                    hasBest = true;
                    bestWater = water;
                    bestX = x;
                    bestZ = z;
                }
            }
            // 20 次全不合格（水域红线 / 全被白圈挡住）：取水域最低候选；一个候选都没有兜中心。
            return new double[]{bestX, bestZ};
        }

        /** 每 20 tick 撒 2~3 枚炸弹（需求模块四 1）：圆内均匀分布，高空自由落体。 */
        private void spawnBombWave(MinecraftServer server) {
            ServerLevel world = server == null ? null : server.getLevel(dimension);
            if (world == null) {
                return;
            }
            int count = MIN_BOMBS_PER_WAVE
                    + (random.nextInt(MAX_BOMBS_PER_WAVE - MIN_BOMBS_PER_WAVE + 1));
            // 高空生成：比建筑上限再高 16 格，给足坠落观感（弱排水后基本落向陆地）。
            double spawnY = world.getMaxBuildHeight() + 16.0;
            for (int i = 0; i < count; i++) {
                double angle = random.nextDouble() * Math.PI * 2.0;
                // sqrt：圆内均匀分布（否则炸弹会堆在圆心附近）。
                double offset = radius * Math.sqrt(random.nextDouble());
                double x = centerX + Math.cos(angle) * offset;
                double z = centerZ + Math.sin(angle) * offset;
                BombEntity bomb = new BombEntity(ModEntities.BOMB, world);
                bomb.setPos(x, spawnY, z);
                world.addFreshEntity(bomb);
            }
        }

        private static double clamp(double v, double lo, double hi) {
            return Math.max(lo, Math.min(hi, v));
        }
    }
}
