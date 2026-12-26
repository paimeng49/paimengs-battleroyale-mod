package com.paimeng.battleroyale.map;

import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * [BR-MTR-LOAD] 让 MTR 认识动态创建的比赛维度（{@code battleroyale_game:<mapId>_r<n>}）。
 *
 * <p>MTR（含晏阳 MTR-YanYang 4.0.5 分支）只在 server-started 时给【当时已加载的世界】
 * 逐个建 Simulator 并从 {@code <存档>/mtr/<namespace>/<path>/} 读盘；每个已加载世界的
 * 铁路操作按 {@code WORLD_ID_LIST.indexOf(worldId)} 下标对到 Simulator。比赛维度是开局
 * 时才建的，MTR 根本不知道它——磁盘复制再正确，游戏里也不会有车站/线路/列车。
 *
 * <p>本类用纯反射做最小补挂钩子（MTR 缺席时完全静默）：
 * <ol>
 *   <li>{@link #beginLoad}：在后台 IO 线程构造并加载该维度的 Simulator（FileLoader 是
 *       构造期同步读盘，8765 个文件要几秒，不能放主线程）；</li>
 *   <li>{@link #commit}：在 ServerLevel 创建成功后（主线程）把维度 ID 追加进
 *       {@code Init.WORLD_ID_LIST}、把 Simulator 追加进 {@code Main.simulators}
 *       （两个列表保持同一下标顺序），并按 MTR 自己的方式把 tick() 挂到它的
 *       {@code scheduledExecutorService} 上（scheduleAtFixedRate，周期 = MILLISECONDS_PER_TICK）；</li>
 *   <li>{@link #unload}：房间退役时从两个列表摘掉并取消调度，防止 MTR 继续把内存状态
 *       写回刚被清理的目录、也防止重开房间时用到旧内存而不是重新复制的文件。</li>
 * </ol>
 *
 * <p>兼容三套包名/架构：
 * <ol>
 *   <li>晏阳 MTR-YanYang（{@code org.mtr.mod.Init}，基于官方 4.0.5）——WORLD_ID_LIST + Simulator 架构；</li>
 *   <li>官方旧架构（{@code mtr.mod.Init}）——同上，只是包根不同；</li>
 *   <li>YMTR（Yomi's Minecraft Transit Railway，{@code mtr.*}，1.20.1 的 3.6.x 系列起）——
 *       架构已重写：没有 Init/Main/Simulator，取而代之是每维度一个
 *       {@code mtr.data.RailwayData}（SavedData），由 {@code RailwayData.getInstance(world)}
 *       在首次访问时惰性建实例并同步从 {@code <存档>/mtr/<namespace>/<path>/} 读文件
 *       （目录规则与前两者相同，RoomMtrCopy 复制的位置直接可用）；它的 tick 走
 *       {@code ServerTickEvents.START_SERVER_TICK} 遍历 {@code server.getWorlds()}，
 *       动态维度天然会被扫到，<b>不需要</b>往任何登记表里挂名。本钩子在该模式下只做：
 *       beginLoad 打印磁盘证据；commit 主动调一次 getInstance 把几秒级的读盘卡在
 *       建维度时刻完成（而不是玩家入场后的第一个 tick）；unload 只留日志。</li>
 * </ol>
 * 只做 MTR 的加载登记，不碰区块复制、房间清理与多房间逻辑。
 */
public final class MtrRuntimeLoader {
    private static final Logger LOGGER = LoggerFactory.getLogger("battleroyale");
    private static final String[] INIT_CLASS_CANDIDATES = { "org.mtr.mod.Init", "mtr.mod.Init" };
    /** YMTR 1.20.1 新架构（逐维度惰性 RailwayData）的探测候选。 */
    private static final String[] LAZY_RAILWAY_DATA_CANDIDATES = { "mtr.data.RailwayData", "org.mtr.data.RailwayData" };

    // ---- 反射句柄（probe() 成功后非空） ----
    private static boolean probed;
    private static Class<?> simulatorClass;
    private static Field initMainField;
    private static Field worldIdListField;
    private static Field mainSimulatorsField;
    private static Field mainExecutorField;
    private static Method simulatorTickMethod;
    private static long tickPeriodMillis;

    // ---- YMTR 新架构句柄（lazyMode 时非空） ----
    private static boolean lazyMode;
    private static Method railwayDataGetInstance;

    /** dimId -> 已登记的 Simulator；dimId -> 调度句柄。房间摘除时同步清掉。 */
    private static final Map<String, Object> LOADED = new ConcurrentHashMap<>();
    private static final Map<String, ScheduledFuture<?>> FUTURES = new ConcurrentHashMap<>();

    /** IO 线程构造完成的待登记句柄；由主线程 commit 挂进 MTR。 */
    public static final class Pending {
        private final Object simulator;
        private final String dimensionId;

        private Pending(Object simulator, String dimensionId) {
            this.simulator = simulator;
            this.dimensionId = dimensionId;
        }
    }

    private MtrRuntimeLoader() {}

    /**
     * 后台 IO 线程调用（migrateMtr 之后）：读盘构造本维度的 MTR Simulator。
     * 返回 null = 不需要/不能登记（MTR 缺席、还没走完 server-started、目录为空、
     * 或 MTR 已经认识这个维度），调用方直接把 null 传回 commit 即可。
     */
    public static synchronized Pending beginLoad(MinecraftServer server, ResourceKey<Level> key) {
        if (server == null || key == null || !probe()) {
            return null;
        }
        if (lazyMode) {
            beginLoadLazy(server, key);
            String dimId = dimensionId(key.location());
            return new Pending(null, dimId);
        }
        try {
            Object main = initMainField.get(null);
            if (main == null) {
                LOGGER.info("[BR-MTR-LOAD] MTR 尚未完成 server-started（主模拟未建），跳过运行时登记：{}（该维度若在建服前已挂载会由 MTR 原生加载）",
                        key.location());
                return null;
            }
            String dimId = dimensionId(key.location());
            List<Object> worldIds = worldIdList(main);
            if (worldIds.contains(dimId)) {
                LOGGER.info("[BR-MTR-LOAD] MTR 已认识维度 {}（可能为启动预挂载后被 MTR 原生登记），跳过重复登记", dimId);
                return null;
            }
            Path mtrRoot = server.getWorldPath(LevelResource.ROOT).resolve("mtr");
            Path dimDir = mtrRoot.resolve(key.location().getNamespace()).resolve(key.location().getPath());
            if (!hasRegularFile(dimDir)) {
                LOGGER.warn("[BR-MTR-LOAD] 维度铁路目录不存在或为空，MTR 无数据可加载：{}", dimDir);
                return null;
            }
            List<String> dims = new ArrayList<>();
            for (Object o : worldIds) {
                dims.add(String.valueOf(o));
            }
            dims.add(dimId);
            Constructor<?> ctor = simulatorClass.getConstructor(String.class, String[].class, Path.class, boolean.class);
            long t0 = System.currentTimeMillis();
            Object simulator = ctor.newInstance(dimId, dims.toArray(new String[0]), mtrRoot, false);
            LOGGER.info("[BR-MTR-LOAD] Simulator 读盘完成（后台线程）：维度={}，目录={}，耗时 {}ms",
                    dimId, dimDir, System.currentTimeMillis() - t0);
            return new Pending(simulator, dimId);
        } catch (Throwable t) {
            LOGGER.warn("[BR-MTR-LOAD] 构造 MTR 维度模拟器失败（跳过登记，不影响进图）：{}", key.location(), t);
            return null;
        }
    }

    /**
     * 主线程调用（buildWorld 成功之后）：把 Pending 挂进 MTR 的登记表与模拟列表，
     * 并按 MTR 自身的启动方式调度其 tick()。
     */
    public static synchronized void commit(MinecraftServer server, ResourceKey<Level> key, Pending pending) {
        if (pending == null) {
            return;
        }
        if (!probe()) {
            return;
        }
        if (lazyMode) {
            commitLazy(server, key, pending);
            return;
        }
        try {
            Object main = initMainField.get(null);
            if (main == null) {
                LOGGER.warn("[BR-MTR-LOAD] 提交时 MTR 主模拟已不存在，丢弃登记：{}", pending.dimensionId);
                return;
            }
            List<Object> worldIds = worldIdList(main);
            if (worldIds.contains(pending.dimensionId)) {
                LOGGER.info("[BR-MTR-LOAD] 提交时维度已在 MTR 列表中，丢弃重复登记：{}", pending.dimensionId);
                return;
            }
            worldIds.add(pending.dimensionId);
            mainSimulatorsField.set(main, appendSimulator(main, pending.simulator));
            ScheduledExecutorService executor = (ScheduledExecutorService) mainExecutorField.get(main);
            Object simulator = pending.simulator;
            Runnable tickTask = () -> {
                try {
                    simulatorTickMethod.invoke(simulator);
                } catch (Throwable t) {
                    LOGGER.warn("[BR-MTR-LOAD] 维度 {} 的 MTR 模拟 tick 异常（单次，忽略）", pending.dimensionId, t);
                }
            };
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(
                    tickTask, 0L, tickPeriodMillis, TimeUnit.MILLISECONDS);
            LOADED.put(pending.dimensionId, simulator);
            FUTURES.put(pending.dimensionId, future);
            LOGGER.info("[BR-MTR-LOAD] 已把动态维度登记进 MTR：{}，当前 MTR 维度列表={}，simulator 数={}",
                    pending.dimensionId, worldIds, simulators(main).size());
        } catch (Throwable t) {
            LOGGER.warn("[BR-MTR-LOAD] 登记维度进 MTR 失败（跳过，不影响进图）：{}", key == null ? pending.dimensionId : key.location(), t);
        }
    }

    /**
     * 主线程调用（房间退役、删除磁盘数据之前）：把该维度的 Simulator 从 MTR 摘除并停掉调度。
     * 之后重开房间会重新复制磁盘并由 beginLoad/commit 重新登记一份干净的内存状态。
     */
    public static synchronized void unload(ResourceKey<Level> key) {
        if (key == null || !probe()) {
            return;
        }
        String dimId = dimensionId(key.location());
        if (lazyMode) {
            // YMTR 新架构没有跨维度的登记表：RailwayData 挂在 ServerLevel 自己的
            // SavedData 上，level 从服务器摘除后随之释放，无残留内存状态可清。
            // 只要 GameWorldManager 保持「先退役 level、再删磁盘」的顺序即可。
            if (LOADED.remove(dimId) != null || FUTURES.remove(dimId) != null) {
                // 理论上不会走到（lazy 模式不写这两个表），防御性清理
                LOGGER.info("[BR-MTR-LOAD] YMTR 惰性模式下清理了意外的残留登记：{}", dimId);
            }
            LOGGER.info("[BR-MTR-LOAD] YMTR 惰性模式：维度 {} 退役，随 level 卸载自动释放，无需摘除登记", dimId);
            return;
        }
        ScheduledFuture<?> future = FUTURES.remove(dimId);
        if (future != null) {
            future.cancel(false);
        }
        if (LOADED.remove(dimId) == null) {
            return; // 从未由本钩子登记过（MTR 未安装 / 启动原生登记但维度未退役清理）
        }
        try {
            Object main = initMainField.get(null);
            if (main == null) {
                return;
            }
            List<Object> worldIds = worldIdList(main);
            int index = worldIds.indexOf(dimId);
            if (index >= 0) {
                worldIds.remove(index);
            }
            mainSimulatorsField.set(main, removeSimulatorAt(main, index >= 0 ? index : Integer.MAX_VALUE));
            LOGGER.info("[BR-MTR-LOAD] 已从 MTR 摘除房间维度：{}，剩余维度={}", dimId, worldIds);
        } catch (Throwable t) {
            LOGGER.warn("[BR-MTR-LOAD] 从 MTR 摘除维度失败（忽略）：{}", dimId, t);
        }
    }

    /** 关服清理：MTR 的 executor 会随 Main.stop 一起停，这里只丢引用。 */
    public static synchronized void onServerStopping() {
        LOADED.clear();
        FUTURES.clear();
    }

    // ==================================================================
    // 内部
    // ==================================================================

    /** YMTR 惰性架构：beginLoad 只做磁盘证据打印（后台线程），真正的读盘预热在 commit。 */
    private static void beginLoadLazy(MinecraftServer server, ResourceKey<Level> key) {
        try {
            Path dimDir = server.getWorldPath(LevelResource.ROOT)
                    .resolve("mtr").resolve(key.location().getNamespace()).resolve(key.location().getPath());
            long[] stats = countFilesAndBytes(dimDir);
            if (stats[0] == 0L) {
                LOGGER.warn("[BR-MTR-LOAD] YMTR 惰性模式：维度铁路目录不存在或为空，MTR 将建空数据：{}", dimDir);
                return;
            }
            LOGGER.info("[BR-MTR-LOAD] YMTR 惰性模式：磁盘数据就绪，目录={}，文件 {} 个，共 {} KB（首次访问时由 MTR 读盘，commit 阶段主动预热）",
                    dimDir, stats[0], stats[1] / 1024L);
        } catch (Throwable t) {
            LOGGER.warn("[BR-MTR-LOAD] YMTR 惰性模式：预检维度铁路目录失败（不阻断建维度）：{}", key.location(), t);
        }
    }

    /**
     * YMTR 惰性架构：ServerLevel 建好后主动调一次 RailwayData.getInstance(level)，
     * 把几秒级的同步读盘卡在创建维度这一刻完成，而不是留给玩家入场后的第一个 tick。
     * MTR 自身的 tick（START_SERVER_TICK 遍历 server.getWorlds()）随后会复用同一实例。
     */
    private static void commitLazy(MinecraftServer server, ResourceKey<Level> key, Pending pending) {
        if (server == null || key == null) {
            return;
        }
        try {
            Object level = server.getLevel(key);
            if (level == null) {
                LOGGER.warn("[BR-MTR-LOAD] YMTR 惰性模式预热跳过：commit 时还拿不到 ServerLevel {}", key.location());
                return;
            }
            long t0 = System.currentTimeMillis();
            Object instance = railwayDataGetInstance.invoke(null, level);
            if (instance == null) {
                LOGGER.warn("[BR-MTR-LOAD] YMTR 惰性模式：getInstance({}) 返回 null，MTR 未对该维度建铁路数据", pending.dimensionId);
                return;
            }
            LOADED.put(pending.dimensionId, instance);
            LOGGER.info("[BR-MTR-LOAD] YMTR 惰性模式：已主动触发维度 {} 的铁路数据读盘（{}ms，实例 {}）",
                    pending.dimensionId, System.currentTimeMillis() - t0,
                    instance.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(instance)));
        } catch (Throwable t) {
            LOGGER.warn("[BR-MTR-LOAD] YMTR 惰性模式：预热 getInstance 失败（MTR 会退回在首个 tick 自行加载，不阻断进图）：{}",
                    key.location(), t);
        }
    }

    /** 递归统计目录内普通文件个数与总字节数；目录不存在/读取失败返回 {0,0}。 */
    private static long[] countFilesAndBytes(Path directory) {
        long[] out = new long[2];
        if (!Files.isDirectory(directory)) {
            return out;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.filter(Files::isRegularFile).forEach(p -> {
                out[0]++;
                try {
                    out[1] += Files.size(p);
                } catch (Exception ignored) {
                    // 单文件不可读不影响总数
                }
            });
        } catch (Exception e) {
            LOGGER.warn("[BR-MTR-LOAD] 统计铁路目录失败：{}（{}）", directory, e.toString());
        }
        return out;
    }

    private static String dimensionId(ResourceLocation location) {
        return location.getNamespace() + "/" + location.getPath();
    }

    private static boolean hasRegularFile(Path directory) {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.anyMatch(Files::isRegularFile);
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> worldIdList(Object main) throws Exception {
        return (List<Object>) worldIdListField.get(null);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> simulators(Object main) throws Exception {
        return (List<Object>) mainSimulatorsField.get(main);
    }

    /** 返回「旧列表元素 + 新 Simulator」构成的新不可变列表。 */
    @SuppressWarnings("unchecked")
    private static Object appendSimulator(Object main, Object simulator) throws Exception {
        List<Object> current = simulators(main);
        Class<?> listClass = current.getClass();
        List<Object> merged = new ArrayList<>(current);
        merged.add(simulator);
        return newImmutableList(listClass, merged);
    }

    /** 返回去掉下标 index 元素后的新不可变列表。 */
    private static Object removeSimulatorAt(Object main, int index) throws Exception {
        List<Object> current = simulators(main);
        Class<?> listClass = current.getClass();
        List<Object> remaining = new ArrayList<>(current);
        if (index >= 0 && index < remaining.size()) {
            remaining.remove(index);
        }
        return newImmutableList(listClass, remaining);
    }

    private static Object newImmutableList(Class<?> immutableClass, Collection<?> source) throws Exception {
        return immutableClass.getConstructor(Collection.class).newInstance(new ArrayList<>(source));
    }

    private static boolean probe() {
        if (probed) {
            return simulatorClass != null || lazyMode;
        }
        probed = true;
        for (String initName : INIT_CLASS_CANDIDATES) {
            try {
                Class<?> initClass = Class.forName(initName);
                String root = initName.substring(0, initName.length() - "mod.Init".length());
                Class<?> mainClass = Class.forName(root + "core.Main");
                Class<?> simClass = Class.forName(root + "core.simulation.Simulator");
                Field mainField = initClass.getDeclaredField("main");
                Field idsField = initClass.getDeclaredField("WORLD_ID_LIST");
                Field simsField = mainClass.getDeclaredField("simulators");
                Field execField = mainClass.getDeclaredField("scheduledExecutorService");
                Method tick = simClass.getMethod("tick");
                mainField.setAccessible(true);
                idsField.setAccessible(true);
                simsField.setAccessible(true);
                execField.setAccessible(true);
                tickPeriodMillis = mainClass.getField("MILLISECONDS_PER_TICK").getLong(null);
                simulatorClass = simClass;
                initMainField = mainField;
                worldIdListField = idsField;
                mainSimulatorsField = simsField;
                mainExecutorField = execField;
                simulatorTickMethod = tick;
                LOGGER.info("[BR-MTR-LOAD] 已接入 MTR 运行时接口（登记制架构）：{}（tick 周期 {}ms）", initName, tickPeriodMillis);
                return true;
            } catch (Throwable ignored) {
                // 尝试下一套包名；全部失败再探测 YMTR 新架构
            }
        }
        // YMTR（Yomi's Minecraft Transit Railway）1.20.1 起为逐维度惰性架构：
        // mtr.data.RailwayData.getInstance(World)（静态、单参、返回自身），无 Init/Main/Simulator。
        for (String rdName : LAZY_RAILWAY_DATA_CANDIDATES) {
            try {
                Class<?> rdClass = Class.forName(rdName);
                Method getInstance = null;
                for (Method m : rdClass.getMethods()) {
                    if (m.getName().equals("getInstance") && java.lang.reflect.Modifier.isStatic(m.getModifiers())
                            && m.getParameterCount() == 1 && rdClass.isAssignableFrom(m.getReturnType())) {
                        getInstance = m;
                        break;
                    }
                }
                if (getInstance == null) {
                    continue;
                }
                railwayDataGetInstance = getInstance;
                lazyMode = true;
                LOGGER.info("[BR-MTR-LOAD] 已识别 YMTR 新架构（逐维度惰性 RailwayData）：{}，动态维度将由 MTR 自身按 world 遍历自动加载，本钩子只做预热与诊断", rdName);
                return true;
            } catch (Throwable ignored) {
                // 尝试下一个候选
            }
        }
        LOGGER.info("[BR-MTR-LOAD] 未找到可接入的 MTR 运行时接口（未安装 MTR/YMTR 或版本结构不同），跳过动态维度登记");
        return false;
    }
}
