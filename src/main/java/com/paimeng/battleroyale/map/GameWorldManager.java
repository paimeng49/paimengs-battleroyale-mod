package com.paimeng.battleroyale.map;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.match.MatchRoom;

import com.google.common.collect.ImmutableList;
import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.FlightManager;
import com.paimeng.battleroyale.game.GameManager;
import com.paimeng.battleroyale.game.GameModeManager;
import com.paimeng.battleroyale.game.InventoryIsolation;
import com.paimeng.battleroyale.team.MatchTeam;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.match.MapQueue;
import com.paimeng.battleroyale.mixin.MinecraftServerAccessor;
import com.paimeng.battleroyale.network.LootPointsSync;
import com.paimeng.battleroyale.util.BrText;
import net.minecraft.world.item.ItemStack;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.util.Mth;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * 游戏维度管理器：把框选区域复制成独立维度 battleroyale_game:&lt;mapId&gt;。
 *
 * <p>与 {@link EditWorldManager}（编辑副本，直接挂载 import 存档目录、不保存）不同：
 * <ul>
 *   <li>选区区块被复制进游戏维度自己的 region 目录（存档根 /battleroyale_game/&lt;mapId&gt;/region），
 *       由 {@link DimensionTypeMixin} 重定向存储目录实现；</li>
 *   <li>区域外是虚空：1.18.2 Yarn 没有 VoidChunkGenerator，这里用空层 FlatLevelSource
 *       （等价原版“Void”超平坦预设）作为区块生成器，未复制的区块自动全是空气；</li>
 *   <li>选区边界不再写屏障墙，改为每 tick 检查玩家：超出选区时静默传送回边界内最近位置；</li>
 *   <li>游戏维度正常落盘（不设置 savingDisabled），出生点设置会保存。</li>
 * </ul>
 *
 * <p><b>线程模型（本轮修复「进维度后客户端一直加载地形」的核心）</b>：
 * <ul>
 *   <li>重 IO（复制几百 MB 的 region 文件、复制几千个 MTR 文件、rebuild 删除旧数据）
 *       全部放到单线程后台执行器 {@link #IO_EXECUTOR}，绝不占服务端主线程——
 *       之前这些操作在 {@code enter} 命令调用栈里同步跑，主线程几十秒不 tick，
 *       区块发不出去，客户端的“加载地形”就永远完不成；</li>
 *   <li>IO 完成后通过 {@code server.execute} 回到主线程，才创建 {@link ServerLevel}
 *       （原版世界构造读写服务器内部状态，必须在主线程，实测通常 1~5 秒）；</li>
 *   <li>创建后给落点区块加 {@link #GAME_SPAWN_TICKET} 强制加载，
 *       并在 {@link #tick} 里等落点区块升到 FULL（最多 30 秒超时兜底）才传送玩家，
 *       保证传送瞬间服务端就能发出区块数据。</li>
 * </ul>
 */
public final class GameWorldManager {
    public static final String DIMENSION_NAMESPACE = "battleroyale_game";
    /** 游戏维度视距（区块数）。 */
    public static final int VIEW_DISTANCE = 12;
    /** 边界软约束余量（格）：玩家坐标允许在 [minX+MARGIN, maxX-MARGIN] 内。 */
    private static final int BOUNDARY_MARGIN = 1;
    /** 落地（出生点）区块加载票据：维度刚创建、玩家还没进时先把出生点区块加载出来。 */
    private static final TicketType<ChunkPos> GAME_SPAWN_TICKET = TicketType.create(
            "battleroyale_game_spawn", Comparator.comparingLong(ChunkPos::toLong));
    /** 出生点票据等级：与原版玩家票据同级，足以把区块推到 FULL。 */
    private static final int GAME_SPAWN_TICKET_LEVEL = 4;
    /** 等待出生点区块加载的最长时间，超时照样传送（比把玩家永远晾在原地好）。 */
    private static final long ENTER_WAIT_TIMEOUT_MS = 30_000L;

    private static final Map<String, ResourceKey<Level>> KEYS = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, Path> STORAGE_ROOTS = new ConcurrentHashMap<>();
    private static final Map<UUID, MapEditSession.ReturnPoint> RETURNS = new ConcurrentHashMap<>();
    /** 正在后台生成的维度键，防止重复排队。 */
    private static final Set<ResourceKey<Level>> PREPARING = ConcurrentHashMap.newKeySet();
    /** 排队等待进入某维度的玩家（生成完成后按序传送）。 */
    private static final Map<ResourceKey<Level>, Set<UUID>> WAITERS = new ConcurrentHashMap<>();
    /** 这些 UUID 是「开局传送」进来的对局玩家：落地走出生岛/地图中心，不发管理员工具。 */
    private static final Set<UUID> MATCH_WAITERS = ConcurrentHashMap.newKeySet();
    /** 维度已创建、正在等出生点区块 FULL 的传送请求。 */
    private static final ConcurrentLinkedQueue<PendingEnter> PENDING_ENTERS = new ConcurrentLinkedQueue<>();
    /** [BR-WORLD-FIX] 正在卸载 / 关服清理中的游戏维度键：isInstanceAlive 据此判实例无效。 */
    private static final Set<ResourceKey<Level>> UNLOADING = ConcurrentHashMap.newKeySet();
    /** 区块复制 + MTR 复制 + 旧数据删除等重 IO 的后台线程（单线程，避免并发写同一维度目录）。 */
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "battleroyale-game-world-io");
        t.setDaemon(true);
        return t;
    });
    private static volatile MinecraftServer currentServer;
    /**
     * [BR-COPY-PROGRESS] 正在复制区块的维度的进度条会话（key = 游戏维度）。
     * 复制期间发起者 / 中途 join 的玩家都从这里领自己的 BossBar，复制结束统一收尾。
     */
    private static final Map<ResourceKey<Level>, CopySession> COPY_SESSIONS = new ConcurrentHashMap<>();
    /** [BR-COPY-PROGRESS] 复制完成/失败后进度条的停留时长：2 秒（40 tick），到时自动移除。 */
    private static final int COPY_BAR_HOLD_TICKS = 40;

    private GameWorldManager() {
    }

    // ==================================================================
    // 维度标识
    // ==================================================================

    // 无后缀的旧比赛维度已废弃；管理员预览也不占用比赛房间目录。
    public static ResourceKey<Level> roomDimension(String mapId, int roomIndex) {
        if (roomIndex < 1 || roomIndex > 8) throw new IllegalArgumentException("房间编号应为 1~8");
        String path = MapManager.safeId(mapId).toLowerCase(java.util.Locale.ROOT) + "_r" + roomIndex;
        if (!path.matches("[a-z0-9_-]+")) throw new IllegalArgumentException("地图编号不合法");
        return KEYS.computeIfAbsent(path,id -> ResourceKey.create(Registries.DIMENSION,new ResourceLocation(DIMENSION_NAMESPACE,id)));
    }
    public static String mapPath(String path) { return path.replaceFirst("(_r[1-8]|_preview)$", ""); }
    public static String mapIdOfRoomDimension(ResourceKey<Level> dimension) { return resolveMapId(dimension); }
    public static ResourceLocation dimensionId(String mapId) { return worldKey(mapId).location(); }
    public static ResourceKey<Level> worldKey(String mapId) {
        MatchRoom room=RoomManager.current();
        if (room.dimension!=null && room.mapId.equals(mapId)) return room.dimension;
        return previewKey(mapId);
    }
    private static ResourceKey<Level> previewKey(String mapId) {
        String path=MapManager.safeId(mapId).toLowerCase(java.util.Locale.ROOT)+"_preview";
        return KEYS.computeIfAbsent(path,id -> ResourceKey.create(Registries.DIMENSION,new ResourceLocation(DIMENSION_NAMESPACE,id)));
    }

    public static boolean isGameWorld(ResourceKey<Level> key) {
        return key != null && DIMENSION_NAMESPACE.equals(key.location().getNamespace());
    }

    /** 由玩家所在维度的键反查地图配置（维度路径是 safeId 小写）。 */
    public static GameMap mapForWorld(ResourceKey<Level> key) {
        if (!isGameWorld(key)) {
            return null;
        }
        MatchRoom room=RoomManager.at(key);
        if (room!=null) return room.map;
        String path = mapPath(key.location().getPath());
        for (GameMap map : MapManager.INSTANCE.listMaps()) {
            if (MapManager.safeId(map.mapId).toLowerCase(java.util.Locale.ROOT).equals(path)) {
                return map;
            }
        }
        return null;
    }

    /**
     * 从维度注册键还原地图表里记录的真实 mapId：
     * 剥离 {@code battleroyale_game:} 前缀得到维度路径（safeId 小写），
     * 再与每张地图的 safeId 松散匹配，返回 JSON 里原样的 mapId；找不到时返回原路径。
     */
    public static String resolveMapId(ResourceKey<Level> key) {
        if (!isGameWorld(key)) {
            return null;
        }
        MatchRoom room=RoomManager.at(key);
        if (room!=null) return room.mapId;
        String path = mapPath(key.location().getPath());
        for (GameMap map : MapManager.INSTANCE.listMaps()) {
            if (MapManager.safeId(map.mapId).toLowerCase(java.util.Locale.ROOT).equals(path)) {
                return map.mapId;
            }
        }
        return path;
    }

    /** 供 DimensionTypeMixin 重定向存储目录；未注册的键返回 null（走原版逻辑）。 */
    public static Path storageRootFor(ResourceKey<Level> key) {
        return STORAGE_ROOTS.get(key);
    }

    /**
     * [BR-LAG] 当前是否有游戏维度正在后台生成（复制区块 / 迁移 MTR 期间）。
     * 只给卡顿探针读，让卡顿日志能说明"当时房主正在复制大地图"。
     */
    public static boolean isPreparingAny() {
        return !PREPARING.isEmpty();
    }

    /**
     * 服务器启动（createWorlds 完成时）把磁盘上已存在数据的游戏维度全部挂载进
     * {@code MinecraftServer.worlds}。
     *
     * <p>修复「Unknown respawn dimension battleroyale_game:xxx, defaulting to overworld」：
     * 原版 {@code PlayerManager.createPlayer} 读玩家存档里的 Dimension 标签后用
     * {@code server.getLevel(key)} 找维度；以前游戏维度只在玩家 enter 时才创建，
     * 重启后登录瞬间维度还没挂载，就报这条警告并把人丢回主世界（在维度里下线的人
     * 重生点也找不到维度）。启动时预挂载后，重生点、传送按 key 都能查到世界实例。
     */
    public static void registerSavedWorldsAtStartup(MinecraftServer server) {
        if (server == null) {
            return;
        }
        currentServer = server;
        for (GameMap map : MapManager.INSTANCE.listMaps()) {
            try {
                if (map.mapId == null || map.mapId.isBlank()) {
                    continue;
                }
                ResourceKey<Level> key = worldKey(map.mapId);
                // [BR-WORLD-FIX] 卸载中的键跳过：上一场对局的维度还在关服清理里，不能提前挂新实例。
                if (server.getLevel(key) != null || PREPARING.contains(key) || UNLOADING.contains(key)) {
                    continue;
                }
                Path root = dimensionRoot(server, key);
                if (!hasMcaFiles(root.resolve("region"))) {
                    continue; // 没生成过数据，保持懒创建：首次 enter 再后台复制
                }
                STORAGE_ROOTS.put(key, root);
                // 启动预挂载不经过 prepareAsync，也必须先准备该维度的铁路目录。
                migrateMtr(server, map, key);
                ServerLevel world = buildWorld(server, map, key, 0);
                BlockPos landing = landingPos(map, world);
                ChunkPos landingChunk = new ChunkPos(landing);
                world.getChunkSource().addRegionTicket(
                        GAME_SPAWN_TICKET, landingChunk, GAME_SPAWN_TICKET_LEVEL, landingChunk);
                BattleRoyaleMod.LOGGER.info("[GameWorld] 启动预挂载游戏维度 {}（重生点/传送按 key 可查）",
                        key.location());
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.warn("启动预挂载游戏维度 {} 失败：{}", map.mapId, t.toString());
            }
        }
    }

    // ==================================================================
    // 进入 / 后台生成
    // ==================================================================

    /**
     * 管理员进入游戏维度。维度已存在时同步传送；不存在时把重 IO 排到后台线程，
     * 完成回主线程建世界，出生点区块加载到 FULL 后自动传送玩家。
     * 成功（含“已排队后台生成”）返回 null，失败返回错误文案。
     */
    public static String enter(ServerPlayer player, String mapId) {
        return enter(player, mapId, false);
    }

    /** 等待玩家进入报名地图的游戏维度，落点使用出生岛中心，不发管理员工具。 */
    public static String enterAsWaitingPlayer(ServerPlayer player, String mapId) {
        return enter(player, mapId, true);
    }

    /**
     * 进入维度通用流程。
     *
     * @param match true = 开局传送：落地走出生岛中心（未设置则地图中心），
     *              不记录返回点、不发管理员工具；false = 管理员进入。
     */
    private static String enter(ServerPlayer player, String mapId, boolean match) {
        MinecraftServer server = player.getServer();
        if (server == null) {
            return "服务器尚未就绪";
        }
        GameMap map = match ? RoomManager.config(mapId) : MapManager.INSTANCE.getMap(mapId);
        if (map == null) {
            return "地图不存在：" + mapId;
        }
        ResourceKey<Level> key = match ? worldKey(map.mapId) : previewKey(map.mapId);
        if (!match && RoomManager.at(player.level().dimension())!=null) return "请先退出当前房间。";
        ResourceKey<Level> fromKey = player.level().dimension();
        if (!match && !isGameWorld(fromKey)) {
            RETURNS.put(player.getUUID(), new MapEditSession.ReturnPoint(
                    fromKey, player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot()));
        }
        ServerLevel existing = server.getLevel(key);
        // [BR-WORLD-FIX] 按 key 能查到实例 ≠ 实例可用：如果它还挂在"正在卸载 /
        // 关服清理 / 失去服务器引用"的半死状态，先强制走完整卸载流程清理旧实例，
        // 再按"维度不存在"的正常路径重建，绝不把玩家塞进半死世界（卡"加载地形中"的根源）。
        if (existing != null && !isInstanceAlive(existing, key)) {
            BattleRoyaleMod.LOGGER.warn("[GameWorld] 游戏维度 {} 的旧实例处于失效/卸载中状态，强制清理后重建",
                    key.location());
            unloadGameWorld(server, existing);
            existing = null;
        }
        if (existing != null) {
            // [BR-SPAWN] 1.20.1 等价写法（旧 1.18.2 为 world.setMobSpawnOptions(false,false)）：
            // 维度级刷怪开关仍藏在 ServerChunkCache 的 spawnFriendlies/spawnEnemies 字段上，
            // Mojang 把 setter 挪成了 ChunkSource#setSpawnSettings(animals, monsters)。
            existing.getChunkSource().setSpawnSettings(false, false);
            // 已经建好的维度：落点区块已 FULL 就立即传送；
            // 刚重启预挂载的世界区块还没加载，先挂票据排队等 FULL，避免客户端卡在“加载地形中”。
            BlockPos landing = match ? matchLanding(map, existing) : landingPos(map, existing);
            ChunkPos landingChunk = new ChunkPos(landing);
            net.minecraft.world.level.chunk.LevelChunk readyChunk = (net.minecraft.world.level.chunk.LevelChunk) existing.getChunkSource().getChunk(
                    landingChunk.x, landingChunk.z, ChunkStatus.FULL, false);
            if (readyChunk != null && readyChunk.getStatus().isOrAfter(ChunkStatus.FULL)) {
                if (match) {
                    doMatchTeleport(player, existing, map);
                } else {
                    doTeleport(player, existing, map);
                }
            } else {
                existing.getChunkSource().addRegionTicket(
                        GAME_SPAWN_TICKET, landingChunk, GAME_SPAWN_TICKET_LEVEL, landingChunk);
                PENDING_ENTERS.add(new PendingEnter(player.getUUID(), key, map, match, landing));
                player.displayClientMessage(BrText.of("游戏维度 " + mapId
                        + " 已在服务器里，正在加载落点区块，就绪后自动传送……"), false);
            }
            return null;
        }
        Set<UUID> waiters = WAITERS.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet());
        waiters.add(player.getUUID());
        if (match) {
            MATCH_WAITERS.add(player.getUUID());
        }
        if (PREPARING.contains(key)) {
            // [BR-COPY-PROGRESS] 复制正在进行中：给这位中途 join 的玩家挂一条
            // 「游戏地图正在加载中 (x%)，请稍候...」进度条，完成传送后自动移除。
            addCopyBar(COPY_SESSIONS.get(key), player.getUUID(), true);
            player.displayClientMessage(BrText.of(match
                    ? "对局地图 " + mapId + " 的游戏维度正在后台生成，完成后会自动把你传送进场。"
                    : "游戏维度 " + mapId + " 正在后台生成，完成后会自动传送你进去。"), false);
            return null;
        }
        player.displayClientMessage(BrText.of("游戏维度 " + mapId
                + " 开始生成：区块复制在后台进行（不会卡住游戏），完成后会自动传送你进去……"), false);
        prepareAsync(server, map, key);
        return null;
    }

    /**
     * 开局传送入口（GameManager 切到 PREPARING 时由主类订阅者调用）：
     * 按每位对局玩家等待队列里的地图，把他们送进对应的游戏维度，
     * 落地出生岛中心（spawnAreaSet=true，Y 取岛内地表顶部），未设置则地图中心。
     */
    public static void teleportRosterToGameWorld(MinecraftServer server) {
        if (server == null) {
            return;
        }
        for (String name : GameManager.current().getRoster()) {
            ServerPlayer player = server.getPlayerList().getPlayerByName(name);
            if (player == null) {
                continue; // 离线报名者：本轮静默跳过
            }
            String mapId = MapQueue.current().waitingMapOf(player.getUUID());
            if (mapId == null) {
                player.displayClientMessage(BrText.of("你没在任何地图的等待队列里，无法传送进场；"
                        + "请用 /paimengmods br join <mapId> 加入地图后重新开局"), false);
                continue;
            }
            String error = enter(player, mapId, true);
            if (error != null) {
                player.displayClientMessage(BrText.of("传送进场失败：" + error), false);
            }
        }
    }

    /** 游戏维度落盘根目录：saves/&lt;当前存档&gt;/battleroyale_game/&lt;mapId&gt;。 */
    public static Path dimensionRoot(MinecraftServer server, ResourceKey<Level> key) {
        return server.getWorldPath(LevelResource.ROOT)
                .resolve("." + DIMENSION_NAMESPACE)
                .resolve(key.location().getPath());
    }

    /** region 目录：saves/&lt;当前存档&gt;/battleroyale_game/&lt;mapId&gt;/region。 */
    public static Path regionDir(MinecraftServer server, ResourceKey<Level> key) {
        return dimensionRoot(server, key).resolve("region");
    }

    /** MTR 数据目录：&lt;当前存档&gt;/mtr/&lt;维度命名空间&gt;/&lt;维度路径&gt;。 */
    public static Path mtrDir(MinecraftServer server, ResourceKey<Level> key) {
        ResourceLocation dimension = key.location();
        return server.getWorldPath(LevelResource.ROOT)
                .resolve("mtr")
                .resolve(dimension.getNamespace())
                .resolve(dimension.getPath());
    }

    /**
     * 硬盘持久化检查（重启后不重复复制的核心）：
     * <ul>
     *   <li>region 目录有 .mca 文件【且带复制完成标记】→ 上次已完整复制过，绝对跳过复制，直接挂载维度；</li>
     *   <li>region 目录有 .mca 但没有完成标记 → 上次复制中断的半成品，返回 false 触发清残重拷；</li>
     *   <li>MTR 数据单独核验，不作为区块已复制的依据；</li>
     *   <li>每次调用都真实 stat 文件系统，不缓存任何 boolean 状态。</li>
     * </ul>
     */
    public static boolean dataAlreadyOnDisk(MinecraftServer server, ResourceKey<Level> key) {
        Path region = regionDir(server, key).toAbsolutePath().normalize();
        boolean hasRegion = hasMcaFiles(region);
        // [BR-COPY-SAFE] 光有 .mca 不算数：必须带复制完成标记才算「上次完整复制过」。
        // 没有标记 = 上次复制被中断的半成品，让它落到 copySelectedChunks 清残重拷，
        // 杜绝「复制中断过一次 → 以后每次进图都永远缺那片区块」。
        boolean completeRegion = hasRegion && MapManager.hasCopyMarker(region);
        BattleRoyaleMod.LOGGER.info("[GameWorld] 检查 region 路径：{}，存在：{}，完成标记：{}",
                region, hasRegion, completeRegion);
        return completeRegion;
    }

    /** 目录（含一层 region 命名）里是否存在 .mca 区块文件。 */
    private static boolean hasMcaFiles(Path directory) {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> paths = Files.list(directory)) {
            return paths.filter(Files::isRegularFile)
                    .anyMatch(p -> p.getFileName().toString().endsWith(".mca"));
        } catch (IOException e) {
            return false;
        }
    }

    /** 后台线程执行重 IO（复制 region、复制 MTR），完成后回到主线程创建世界。 */
    public static void prepareRoom(MinecraftServer server, MatchRoom room, Set<UUID> group) {
        WAITERS.put(room.dimension,new HashSet<>(group));
        prepareAsync(server,room.map,room.dimension);
    }
    public static void cancelRoom(MinecraftServer server, MatchRoom room) {
        var key=room.dimension;
        if(RoomManager.at(key)!=room) return;
        ServerLevel w=server.getLevel(key);
        if(w!=null && !w.players().isEmpty()) { room.state=MatchRoom.State.FAILED; return; }
        if(w!=null) unloadGameWorld(server,w);
        // [BR-MTR-LOAD] 先从 MTR 内存摘掉该维度的 Simulator 并停掉它的 tick，
        // 再删磁盘目录：否则 MTR 会持续把旧内存状态写回刚清空的目录，
        // 重开房间时读到的还是上一间的残留。
        MtrRuntimeLoader.unload(key);
        STORAGE_ROOTS.remove(key); PREPARING.remove(key); WAITERS.remove(key); dropCopySession(key);
        RoomManager.retire(room);
        Path root=dimensionRoot(server,key);
        // [BR-MTR] 维度卸载后同批清掉本房间的 MTR 数据目录，防止残留。
        runWorldIo(()->{try { if(Files.exists(root)) deleteTree(root); } catch(IOException e) { BattleRoyaleMod.LOGGER.error("清理失败房间 {}",key,e); } deleteRoomMtrData(server,key); });
    }
    public static boolean roomLoaded(MinecraftServer server, MatchRoom room) {
        ServerLevel world=server.getLevel(room.dimension);
        if(!isInstanceAlive(world,room.dimension)) throw new IllegalStateException("房间维度失效");
        ChunkPos pos=new ChunkPos(matchLanding(room.map,world));
        if (world.getChunkSource().getChunk(pos.x,pos.z,ChunkStatus.FULL,false)==null) return false;
        com.paimeng.battleroyale.game.mode.TdmShopPlacement.generate(world, room);
        return true;
    }
    public static void landInRoom(ServerPlayer player, MatchRoom room) {
        ServerLevel w=player.server.getLevel(room.dimension);
        doMatchTeleport(player,w,room.map);
        if(player.level()!=w) throw new IllegalStateException("传送失败");
        BattleRoyaleMod.LOGGER.info("[BR-MTR] 玩家已进入比赛维度={}，铁路目录={}（此行不代表 MTR 已加载）",
                room.dimension.location(), mtrDir(player.server, room.dimension).toAbsolutePath().normalize());
        releaseCopyBar(player.getUUID());
    }

    private static void prepareAsync(MinecraftServer server, GameMap map, ResourceKey<Level> key) {
        PREPARING.add(key);
        MatchRoom owner=RoomManager.at(key);
        dropCopySession(key);
        Path root = dimensionRoot(server, key);
        STORAGE_ROOTS.put(key, root);
        // [BR-COPY-PROGRESS] 复制开始前建进度条会话：此刻排队的所有玩家（管理员/房主）
        // 都领到一条「正在生成游戏维度...」蓝色 BossBar，随复制进度刷新百分比。
        final CopySession copySession = beginCopySession(server, map, key);
        BattleRoyaleMod.LOGGER.info("游戏维度加载开始：mapId={}", map.mapId);
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 创建游戏维度入口：BrCommand/GameWorldManager.enter → "
                        + "GameWorldManager.prepareAsync（本方法）→ MapManager.copySelectedChunks；"
                        + "参数：mapId={}，维度键={}，选区（已保存的 GameMap 字段）X {}~{}，Z {}~{}，"
                        + "源存档目录（编辑副本挂载的 import 存档）={}，目标 region 目录={}；"
                        + "流程顺序：后台线程先复制区块数据 → 再回主线程 buildWorld 挂载维度（先复制后建维度，复制只跑一次）",
                map.mapId, key.location(), map.minX, map.maxX, map.minZ, map.maxZ,
                map.sourceArchivePath, regionDir(server, key).toAbsolutePath());
        IO_EXECUTOR.execute(() -> {
            String error = null;
            int copied = 0;
            int repairPlaceholders = 0;
            long copyMs = 0;
            boolean skippedCopy = false;
            boolean diskFatal = false;
            int mtrFiles = 0;
            long mtrMs = 0;
            MtrRuntimeLoader.Pending mtrPending = null;
            try {
                // 每次进入都按硬盘文件系统做持久化检查（不用内存状态缓存）：
                // 目标 region 目录已有【带完成标记的】 .mca 数据 = 上次已经复制完整过，
                // 绝对跳过复制直接挂载，否则退出存档重进会再复制一遍几百 MB 数据，严重卡顿；
                // 有 .mca 却没标记 = 上次中断的半成品 → 不跳过，进 copySelectedChunks 清残重拷。
                if(owner!=null) {
                    if(Files.exists(root)) deleteTree(root);
                    if(Files.exists(root)) throw new IOException("上局房间目录未能清空");
                }
                skippedCopy = owner==null && dataAlreadyOnDisk(server, key);
                if (skippedCopy) {
                    copySession.doneRegions.set(Math.max(1, copySession.totalRegions));
                    BattleRoyaleMod.LOGGER.warn("[BR-COPY-DIAG] 目标游戏维度已有完整数据（region 带完成标记）→ "
                            + "跳过复制，不覆盖已有数据；要按新选区重复制请执行 manager game rebuild {}", map.mapId);
                } else {
                    // [BR-COPY-PROGRESS] 每复制完一个 .mca 分片回调一次：记最新进度，
                    // 再转服务端主线程刷新进度条（IO 线程绝不直接碰 BossBar）。
                    MapManager.CopyProgressListener listener = (done, total) -> {
                        copySession.totalRegions = Math.max(1, total);
                        copySession.doneRegions.accumulateAndGet(done, Math::max);
                        server.execute(() -> refreshCopyBars(copySession));
                    };
                    long t0 = System.currentTimeMillis();
                    // [BR-LAG] 局域网 / 单人存档开放联机时，房主自己的客户端也在这台机器上跑：
                    // 并行度降到 2，把磁盘和 CPU 留一部分给客户端与网络线程，房主不至于"整机卡住"。
                    boolean dedicated = false;
                    try {
                        dedicated = server.isDedicatedServer();
                    } catch (Throwable ignored) {
                    }
                    MapManager.setParallelismLimit(dedicated ? 4 : 2);
                    MapManager.CopyOutcome outcome =
                            MapManager.INSTANCE.copySelectedChunks(map, regionDir(server, key), listener);
                    copyMs = System.currentTimeMillis() - t0;
                    if (outcome.error != null) {
                        // 复制不到任何区块就中止：继续建维度只会得到一个全虚空的世界；
                        // fatal = 写盘致命故障（磁盘满等），主线程要换成「检查磁盘空间」红字提示。
                        error = outcome.error;
                        diskFatal = outcome.fatal;
                    } else if (outcome.skipped) {
                        // copySelectedChunks 内部二次守卫发现目标已存在（带标记）→ 跳过复制，按已有数据挂载。
                        skippedCopy = true;
                        copySession.doneRegions.set(Math.max(1, copySession.totalRegions));
                    } else {
                        copied = outcome.copied;
                        repairPlaceholders = outcome.placeholders;
                    }
                }
                if (error == null) {
                    long t0 = System.currentTimeMillis();
                    mtrFiles = migrateMtr(server, map, key);
                    mtrMs = System.currentTimeMillis() - t0;
                    // [BR-MTR-LOAD] 磁盘复制核验完成后，立刻在后台线程把本维度的 MTR Simulator
                    // 读盘构造好（FileLoader 是构造期同步读盘，几千个文件不能放主线程）。
                    // 主线程登记（commit）等 buildWorld 成功后再做。
                    mtrPending = MtrRuntimeLoader.beginLoad(server, key);
                }
            } catch (Throwable t) {
                error = "游戏维度后台生成异常：" + t;
                BattleRoyaleMod.LOGGER.error("游戏维度 {} 后台生成异常", key.location(), t);
            }
            final String fError = error;
            final int fCopied = copied;
            final int fRepairPlaceholders = repairPlaceholders;
            final long fCopyMs = copyMs;
            final boolean fSkipped = skippedCopy;
            final boolean fDiskFatal = diskFatal;
            final int fMtrFiles = mtrFiles;
            final long fMtrMs = mtrMs;
            final MtrRuntimeLoader.Pending fMtrPending = mtrPending;
            // [BR-COPY-PROGRESS] 无论成败都回主线程收尾：finishPrepare 负责完成/失败时
            // 的进度条定格与 2 秒停留，并保证【复制全部结束后】主线程才建维度、传送玩家。
            server.execute(() -> {
                if(server!=currentServer || COPY_SESSIONS.get(key)!=copySession) return;
                if (owner != null && fError == null) owner.repairPlaceholderChunks = fRepairPlaceholders;
                try { finishPrepare(server, map, key, fError, fCopied, fCopyMs, fSkipped, fDiskFatal, fMtrFiles, fMtrMs, fMtrPending); }
                catch(Throwable t) { BattleRoyaleMod.LOGGER.error("房间加载失败 {}",key,t); notifyPlayers(server,copySession.bars.keySet(),"房间加载失败，请重新匹配"); }
                finally { if(owner!=null && owner.state==MatchRoom.State.COPYING) cancelRoom(server,owner); }
            });
        });
    }

    /** 主线程回调：IO 完成后创建 ServerLevel、挂出生点票据、把排队玩家转入就绪等待队列。 */
    private static void finishPrepare(MinecraftServer server, GameMap map, ResourceKey<Level> key,
                                      String error, int copied, long copyMs, boolean skippedCopy,
                                      boolean diskFatal, int mtrFiles, long mtrMs,
                                      MtrRuntimeLoader.Pending mtrPending) {
        PREPARING.remove(key);
        Set<UUID> waiters = WAITERS.remove(key);
        if (waiters == null) {
            waiters = Set.of();
        }
        // [BR-COPY-PROGRESS] 复制已经全部结束（成功或失败），进度条进入收尾：定格 + 停留 2 秒。
        CopySession copySession = COPY_SESSIONS.get(key);
        if (!server.isRunning()) {
            STORAGE_ROOTS.remove(key);
            dropCopySession(key);
            BattleRoyaleMod.LOGGER.warn("服务器已停止，放弃游戏维度 {} 的创建（区块数据已复制在磁盘上，下次进入自动复用）",
                    key.location());
            return;
        }
        if (error != null) {
            STORAGE_ROOTS.remove(key);
            BattleRoyaleMod.LOGGER.error("游戏维度生成失败：mapId={}，原因：{}", map.mapId, error);
            notifyPlayers(server, waiters, "游戏维度 " + map.mapId + " 生成失败：" + error);
            completeCopySession(copySession, false, diskFatal
                    ? "地图复制失败，请检查服务器磁盘空间！"
                    : "游戏维度生成失败，请查看服务器日志");
            return;
        }
        if (skippedCopy) {
            BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 游戏维度区块复制完成：复用已有数据 0 个区块（未覆盖），耗时 0ms，mapId={}", map.mapId);
        } else {
            BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 游戏维度区块复制完成：{} 个区块，耗时 {}ms，mapId={}",
                    copied, copyMs, map.mapId);
        }
        if (mtrFiles > 0) {
            BattleRoyaleMod.LOGGER.info("游戏维度 MTR 数据复制完成：{} 个文件，耗时 {}ms，mapId={}",
                    mtrFiles, mtrMs, map.mapId);
        }
        ServerLevel world;
        long buildStart = System.currentTimeMillis();
        try {
            // 原版世界构造必须在服务端主线程（内部读写服务器共享状态），
            // 但它只做 region 索引扫描与实体分块装载，通常在数秒内完成。
            world = buildWorld(server, map, key, copied);
        } catch (Exception e) {
            STORAGE_ROOTS.remove(key);
            BattleRoyaleMod.LOGGER.error("游戏维度 {} 创建失败", key.location(), e);
            notifyPlayers(server, waiters, "创建游戏维度失败：" + e.getMessage());
            completeCopySession(copySession, false, "创建游戏维度失败，请查看服务器日志");
            return;
        }
        BattleRoyaleMod.LOGGER.info("游戏维度世界实例创建完成（服务端主线程）：耗时 {}ms，mapId={}",
                System.currentTimeMillis() - buildStart, map.mapId);
        // [BR-MTR-LOAD] ServerLevel 已建好：把 IO 线程预先读盘完成的 MTR Simulator
        // 登记进 MTR（WORLD_ID_LIST + Main.simulators + 挂上它的 tick 调度）。
        // 没有这一步，磁盘上的铁路目录复制得再正确，MTR 也不知道这个动态维度存在。
        MtrRuntimeLoader.commit(server, key, mtrPending);
        // 出生点区块预加载：加票据让主线程 tick 里把它推到 FULL，就绪后才传送玩家。
        BlockPos adminLanding = landingPos(map, world);
        try {
            world.setDefaultSpawnPos(adminLanding, 0f);
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.debug("设置游戏维度出生点失败（不影响进入）: {}", t.toString());
        }
        ChunkPos adminChunk = new ChunkPos(adminLanding);
        world.getChunkSource().addRegionTicket(GAME_SPAWN_TICKET, adminChunk, GAME_SPAWN_TICKET_LEVEL, adminChunk);
        BattleRoyaleMod.LOGGER.info("游戏维度出生点区块已排队加载：{} {}，mapId={}（升到 FULL 后允许玩家进入，最长等 {} 秒）",
                adminChunk.x, adminChunk.z, map.mapId, ENTER_WAIT_TIMEOUT_MS / 1000);
        MatchRoom owner=RoomManager.at(key);
        if(owner!=null) {
            ChunkPos pos=new ChunkPos(matchLanding(map,world));
            world.getChunkSource().addRegionTicket(GAME_SPAWN_TICKET,pos,GAME_SPAWN_TICKET_LEVEL,pos);
            owner.state=MatchRoom.State.LOADING;
            completeCopySession(copySession,true,null);
            return;
        }
        for (UUID playerId : waiters) {
            boolean match = MATCH_WAITERS.remove(playerId);
            BlockPos landing = match ? matchLanding(map, world) : adminLanding;
            ChunkPos landingChunk = new ChunkPos(landing);
            if (!landingChunk.equals(adminChunk)) {
                world.getChunkSource().addRegionTicket(
                        GAME_SPAWN_TICKET, landingChunk, GAME_SPAWN_TICKET_LEVEL, landingChunk);
            }
            PENDING_ENTERS.add(new PendingEnter(playerId, key, map, match, landing));
        }
        // [BR-COPY-PROGRESS] 复制 100%：进度条定格蓝色满格、标题「生成完毕！正在传送...」，
        // 停留 2 秒后自动移除；玩家实际传送成功时也会提前撤掉自己那条（见 tickPendingEnters）。
        completeCopySession(copySession, true, null);
    }

    // ==================================================================
    // [BR-COPY-PROGRESS] 区块复制进度条（BossBar）
    // ==================================================================

    /**
     * 一次后台复制的进度条会话：每个观看者一条自己的 {@link ServerBossEvent}
     * （发起者标题「正在生成游戏维度...」，中途 join 的玩家「游戏地图正在加载中 (x%)，请稍候...」）。
     * done/total 由 IO 线程写、主线程读（volatile + AtomicInteger），
     * 对 BossBar 的一切增删改只发生在服务端主线程。
     */
    private static final class CopySession {
        final MinecraftServer server;
        final ResourceKey<Level> key;
        /** 选区覆盖的 .mca 分片总数（复制开始前由 MapManager 回调报出）。 */
        volatile int totalRegions = 1;
        /** 已处理完的分片数。 */
        final AtomicInteger doneRegions = new AtomicInteger();
        /** 观看者 UUID → 各自的 BossBar 与标题样式（true = join 等待样式）。 */
        final Map<UUID, ServerBossEvent> bars = new ConcurrentHashMap<>();
        final Map<UUID, Boolean> joinerStyle = new ConcurrentHashMap<>();
        /** 完成/失败后的停留 tick 数；-1 = 复制还没结束。 */
        volatile int holdTicks = -1;
        volatile boolean finished;

        CopySession(MinecraftServer server, ResourceKey<Level> key) {
            this.server = server;
            this.key = key;
        }

        /** 复制过程中的百分比：封顶 99%，只有整个复制真正结束才在 completeCopySession 里推成 100%。 */
        int percent() {
            int total = Math.max(1, totalRegions);
            int done = Math.min(Math.max(0, doneRegions.get()), total);
            return done >= total ? 99 : Math.max(0, done * 100 / total);
        }
    }

    /** 主线程：为这次复制建会话，并给此刻已排队的玩家（管理员/房主）挂上进度条。 */
    private static CopySession beginCopySession(MinecraftServer server, GameMap map, ResourceKey<Level> key) {
        CopySession session = new CopySession(server, key);
        COPY_SESSIONS.put(key, session);
        Set<UUID> waiters = WAITERS.get(key);
        if (waiters != null) {
            for (UUID playerId : new ArrayList<>(waiters)) {
                addCopyBar(session, playerId, false);
            }
        }
        return session;
    }

    /** 主线程：给单个玩家挂一条进度条（joiner=true 用「游戏地图正在加载中 (x%)，请稍候...」样式）。 */
    private static void addCopyBar(CopySession session, UUID playerId, boolean joiner) {
        if (session == null || session.finished || session.bars.containsKey(playerId)) {
            return;
        }
        ServerPlayer player = session.server.getPlayerList().getPlayer(playerId);
        if (player == null) {
            return;
        }
        int percent = session.percent();
        ServerBossEvent bar = new ServerBossEvent(copyBarTitle(session, joiner, percent),
                BossEvent.BossBarColor.BLUE, BossEvent.BossBarOverlay.PROGRESS);
        bar.setProgress(Math.max(0.0F, Math.min(1.0F, percent / 100.0F)));
        bar.addPlayer(player);
        session.bars.put(playerId, bar);
        session.joinerStyle.put(playerId, joiner);
    }

    private static Component copyBarTitle(CopySession session, boolean joiner, int percent) {
        var room=RoomManager.at(session.key);
        if(room!=null) return BrText.of("正在生成房间 #"+room.roomIndex+" · "+room.mapId+" ("+percent+"%)");
        if (joiner) {
            return BrText.of("游戏地图正在加载中 (" + percent + "%)，请稍候...");
        }
        return BrText.of("正在生成游戏维度... (" + percent + "%)");
    }

    /** 主线程（由 server.execute 投递）：刷新会话里所有进度条的宽度和百分比标题，顺带清掉已离线玩家的条。 */
    private static void refreshCopyBars(CopySession session) {
        if (session == null || session.finished) {
            return;
        }
        int percent = session.percent();
        for (Map.Entry<UUID, ServerBossEvent> entry : session.bars.entrySet()) {
            UUID playerId = entry.getKey();
            ServerBossEvent bar = entry.getValue();
            if (session.server.getPlayerList().getPlayer(playerId) == null) {
                bar.removeAllPlayers();
                session.bars.remove(playerId);
                session.joinerStyle.remove(playerId);
                continue;
            }
            bar.setProgress(Math.max(0.0F, Math.min(1.0F, percent / 100.0F)));
            bar.setName(copyBarTitle(session, Boolean.TRUE.equals(session.joinerStyle.get(playerId)), percent));
        }
    }

    /** 主线程：复制结束——成功定格蓝条 100%「生成完毕！正在传送...」；失败变红并给观看者发红字。停留 2 秒后统一移除。 */
    private static void completeCopySession(CopySession session, boolean success, String failMessage) {
        if (session == null || session.finished) {
            return;
        }
        session.finished = true;
        session.holdTicks = COPY_BAR_HOLD_TICKS;
        for (Map.Entry<UUID, ServerBossEvent> entry : session.bars.entrySet()) {
            ServerBossEvent bar = entry.getValue();
            if (success) {
                bar.setProgress(1.0F);
                bar.setName(BrText.of("生成完毕！正在传送..."));
            } else {
                bar.setColor(BossEvent.BossBarColor.RED);
                bar.setProgress(Math.max(0.0F, Math.min(1.0F, session.percent() / 100.0F)));
                bar.setName(BrText.of(failMessage));
            }
        }
        if (!success) {
            for (UUID playerId : session.bars.keySet()) {
                ServerPlayer player = session.server.getPlayerList().getPlayer(playerId);
                if (player != null) {
                    player.displayClientMessage(
                            BrText.mutable(failMessage).withStyle(ChatFormatting.RED), false);
                }
            }
        }
    }

    /** 主线程 tick：完成/失败后的 2 秒停留期到点移除全部进度条；会话空了就注销。 */
    private static void tickCopySessions() {
        for (Map.Entry<ResourceKey<Level>, CopySession> entry : COPY_SESSIONS.entrySet()) {
            CopySession session = entry.getValue();
            if (!session.finished) {
                continue;
            }
            if (session.holdTicks > 0) {
                session.holdTicks--;
                continue;
            }
            for (ServerBossEvent bar : session.bars.values()) {
                bar.removeAllPlayers();
            }
            session.bars.clear();
            session.joinerStyle.clear();
            COPY_SESSIONS.remove(entry.getKey());
        }
    }

    /** 主线程：玩家传送进维度 / 取消排队 / 离线时，撤掉他个人的进度条。 */
    private static void releaseCopyBar(UUID playerId) {
        if (playerId == null) {
            return;
        }
        for (CopySession session : COPY_SESSIONS.values()) {
            ServerBossEvent bar = session.bars.remove(playerId);
            session.joinerStyle.remove(playerId);
            if (bar != null) {
                bar.removeAllPlayers();
            }
        }
    }

    /** 主线程：关服等场景立即整会话清条（玩家反正都散了，不留 2 秒停留）。 */
    private static void dropCopySession(ResourceKey<Level> key) {
        CopySession session = COPY_SESSIONS.remove(key);
        if (session == null) {
            return;
        }
        for (ServerBossEvent bar : session.bars.values()) {
            bar.removeAllPlayers();
        }
        session.bars.clear();
        session.joinerStyle.clear();
    }

    /** 主线程创建 ServerLevel 并注册到服务器（不含任何磁盘重 IO）。 */
    private static ServerLevel buildWorld(MinecraftServer server, GameMap map, ResourceKey<Level> key, int copied) {
        ServerLevel overworld = server.overworld();
        if (overworld == null) {
            throw new IllegalStateException("主世界尚未创建");
        }
        Holder<DimensionType> type = overworld.registryAccess()
                .registryOrThrow(Registries.DIMENSION_TYPE)
                .getHolderOrThrow(BuiltinDimensionTypes.OVERWORLD);
        ChunkGenerator generator = createVoidGenerator(server);
        ServerLevelData properties = map.enableFrozenMode
                ? new ReadOnlyLevelData.FrozenWeather(server.getWorldData().overworldData())
                : new ReadOnlyLevelData(server.getWorldData().overworldData());
        MinecraftServerAccessor access = (MinecraftServerAccessor) server;
        ServerLevel world = new ServerLevel(
                server,
                access.battleroyale$getWorkerExecutor(),
                access.battleroyale$getSession(),
                properties,
                key,
                new LevelStem(type, generator),
                SilentWorldGenListener.INSTANCE,
                false,
                overworld.getSeed(),
                ImmutableList.of(),
                false,
                new net.minecraft.world.RandomSequences(0L));
        // [BR-SPAWN] 按维度关闭自然刷怪（替代 1.18.2 的 setMobSpawnOptions(false,false)；
        // 只关我们自己的维度，不碰全局 doMobSpawning 规则，主世界不受影响）。
        world.getChunkSource().setSpawnSettings(false, false);
        world.getChunkSource().setViewDistance(VIEW_DISTANCE);
        world.getChunkSource().setSimulationDistance(VIEW_DISTANCE);
        access.battleroyale$getWorlds().put(key, world);
        // [BR-COPY-DIAG] copied 的语义容易误读：这里是「本次新写了多少区块」，
        // 值为 0 不代表地图是空的，而是上次已经复制完整（完成标记 + region 数据都在盘上），
        // 本次直接复用没再写盘。日志里把两种情况分开写，免得被当成掉区块。
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 游戏维度 {} 已生成：{}，选区 X {}~{}，Z {}~{}，数据目录 {}",
                key.location(),
                copied > 0
                        ? "本次新复制 " + copied + " 个区块"
                        : "本次未写盘（复用磁盘上已有数据，完成标记齐全）",
                map.minX, map.maxX, map.minZ, map.maxZ, STORAGE_ROOTS.get(key));
        return world;
    }

    /**
     * 虚空生成器：1.18.2 Yarn 没有 VoidChunkGenerator（它是高版本才引入的类名），
     * 这里用 FlatLevelSource + 空 layers，效果等同原版“Void”超平坦预设——
     * 没有复制数据的区块自动生成纯空气，即虚空。
     */
    private static ChunkGenerator createVoidGenerator(MinecraftServer server) {
        Holder<net.minecraft.world.level.biome.Biome> biome = server.registryAccess()
                .registryOrThrow(Registries.BIOME)
                .getHolderOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
        FlatLevelGeneratorSettings config = new FlatLevelGeneratorSettings(
                java.util.Optional.empty(), biome, List.of());
        return new FlatLevelSource(config);
    }

    /** 在创建世界之前，独立核验并复制本房间的 MTR 数据。 */
    private static int migrateMtr(MinecraftServer server, GameMap map, ResourceKey<Level> key) {
        return RoomMtrCopy.prepare(map.sourceArchivePath, mtrDir(server, key), key.location().toString());
    }

    /**
     * [BR-MTR] 房间结束/取消后清掉该房间专属的 {@code mtr/battleroyale_game/<房间>/} 数据，
     * 防止残留的线路/列车状态污染下一间同图房间。只可在维度已卸载之后调用；
     * 失败只记日志、不抛异常。
     */
    public static void deleteRoomMtrData(MinecraftServer server, ResourceKey<Level> key) {
        if (server == null || key == null || !isGameWorld(key)) {
            return;
        }
        Path mtr = mtrDir(server, key);
        try {
            if (Files.exists(mtr)) {
                deleteTree(mtr);
                BattleRoyaleMod.LOGGER.info("[BR-MTR] 已清理房间 MTR 数据目录：{}",
                        mtr.toAbsolutePath().normalize());
            }
        } catch (IOException | RuntimeException e) {
            BattleRoyaleMod.LOGGER.warn("[BR-MTR] 清理房间 MTR 数据目录失败，忽略并继续：{}",
                    mtr.toAbsolutePath().normalize(), e);
        }
    }

    // ==================================================================
    // 落地坐标 / 传送
    // ==================================================================

    /** 玩家落地坐标：优先地图出生点，否则选区中心（y 保底高于世界底部 4 格）。 */
    private static BlockPos landingPos(GameMap map, ServerLevel world) {
        if (map.spawnSet) {
            return new BlockPos((int) map.spawnX, (int) map.spawnY, (int) map.spawnZ);
        }
        int x = Math.floorDiv(map.minX + map.maxX, 2);
        int z = Math.floorDiv(map.minZ + map.maxZ, 2);
        int y = Math.max(64, world.getMinBuildHeight() + 4);
        return new BlockPos(x, y, z);
    }

    private static void doTeleport(ServerPlayer player, ServerLevel world, GameMap map) {
        teleportTo(player, world, map, false);
    }

    /** 开局传送落地：出生岛已设置取岛中心顶部，否则取游戏地图（选区）中心。 */
    private static void doMatchTeleport(ServerPlayer player, ServerLevel world, GameMap map) {
        teleportTo(player, world, map, true);
    }

    /**
     * 把玩家传送到游戏维度。
     *
     * @param match true = 开局传送：优先出生岛中心（Y 取岛内地表顶部），未设置则地图中心；
     *              不发管理员工具。false = 管理员进入：走已保存的出生点或选区中心，并补发工具。
     */
    private static void teleportTo(ServerPlayer player, ServerLevel world, GameMap map, boolean match) {
        // [BR-WORLD-FIX] doTeleport / doMatchTeleport 的唯一出口：传送前必须确认
        // 目标 ServerLevel 仍有效（非空、仍挂在服务器、不在卸载中），无效则中止并提示。
        if (player == null || world == null || !isInstanceAlive(world, world.dimension())) {
            if (player != null) {
                player.displayClientMessage(BrText.of("游戏维度实例已失效，传送中止，请重新执行 enter。"), false);
            }
            BattleRoyaleMod.LOGGER.warn("[GameWorld] 传送被拒绝：目标维度实例无效（{}）",
                    world == null ? "null" : world.dimension().location());
            return;
        }
        double x;
        double y;
        double z;
        // 入场依据是目标房间的正式名单，而非传送前玩家所在的大厅或倒计时状态。
        var room = RoomManager.at(world.dimension());
        boolean roomEntry = match && room != null;
        if (roomEntry && !room.isParticipant(player)) throw new IllegalStateException("玩家不在目标房间参赛名单中");
        boolean newArrival = roomEntry && player.serverLevel() != world;
        if (newArrival) GameModeManager.INSTANCE.beforeRoomEntry(player);
        // [BR-INVISO] 开局传送（含 br join 落岛与 PREPARING 统一进场）：
        // 传送前把原背包深拷贝进隔离仓并清空当前背包（管理员 match=false 不隔离）。
        if (match) {
            InventoryIsolation.get(player.getServer()).onEnterMatch(player);
        }
        if (match) {
            BlockPos target = matchLanding(map, world);
            x = target.getX() + 0.5;
            y = target.getY();
            z = target.getZ() + 0.5;
        } else if (map.spawnSet) {
            x = map.spawnX;
            y = map.spawnY;
            z = map.spawnZ;
        } else {
            BlockPos center = landingPos(map, world);
            x = center.getX() + 0.5;
            y = center.getY();
            z = center.getZ() + 0.5;
        }
        try {
            if (roomEntry) teleportWithArrivalCheck(player, world, x, y, z, player.getYRot(), player.getXRot());
            else player.teleportTo(world, x, y, z, player.getYRot(), player.getXRot());
        } catch (RuntimeException e) {
            BattleRoyaleMod.LOGGER.warn("传送到游戏维度失败: {}", e.toString());
            player.displayClientMessage(BrText.of("进入游戏维度失败：" + e.getMessage()), false);
            return;
        }
        if (player.serverLevel() != world) return;
        if (roomEntry) GameModeManager.INSTANCE.onRoomArrival(player, room, newArrival);
        // [r-FULLRESET] 开局传送成功落进比赛维度：血量/饥饿/饱和度拉满，
        // 清空上一局残留的药水效果与火（管理员 match=false 进入不重置）。
        if (match) {
            com.paimeng.battleroyale.game.FullStatusReset.apply(player);
        }
        // 把重生点也设进游戏维度（维度已挂载进 worlds，死亡/传送按 key 查得到）：
        // 否则玩家在维度里死亡会被原版丢回主世界重生。
        try {
            player.setRespawnPosition(world.dimension(), new BlockPos((int) x, (int) y, (int) z),
                    player.getYRot(), false, true);
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.debug("设置游戏维度重生点失败（不影响进入）: {}", t.toString());
        }
        syncMapDisplay(player, map);
        if (!match) {
            // 管理员进入游戏维度：发放物资点工具和出生岛工具。
            giveAdminTools(player);
        }
    }

    /** 只在服务端已切到目标世界时容忍换维度监听器的异常；尚未到达则交给原失败路径。 */
    private static void teleportWithArrivalCheck(ServerPlayer player, ServerLevel target,
                                                  double x, double y, double z, float yaw, float pitch) {
        ServerLevel from = player.serverLevel();
        try {
            player.teleportTo(target, x, y, z, yaw, pitch);
        } catch (RuntimeException | LinkageError e) {
            if (from == target || player.serverLevel() != target) throw e;
            InventoryIsolation.get(player.getServer()).warn(player, "已到达目标维度，换维度回调异常，继续后处理", e);
        }
    }

    /** 同步小地图和全屏地图所需的地图编号、物资点及底图。 */
    public static void syncMapDisplay(ServerPlayer player, GameMap map) {
        ServerLevel world = player.serverLevel();
        if (map == null || !isGameWorld(world.dimension())) return;
        MatchRoom room = RoomManager.at(world.dimension());
        if (room != null && !room.mapId.equals(map.mapId)) return;
        LootPointsSync.sendTo(player, map);
        // 切片从已保存地图读取；生成时取玩家所在的实际维度，不按当前线程的房间上下文猜测。
        ensureBaseImagePreloaded(world, MapManager.INSTANCE.getMap(map.mapId));
    }

    /**
     * [BR-MAP-FIX2] 地图底图自动预加载：br join / 开局传送 / 管理员进图落到游戏维度时，
     * 若该地图还没有 {@link MapBaseImage}（管理员没敲过 preview），就在后台线程触发一次
     * {@link MapColorGenerator#generateMapImage(GameMap, ServerLevel)}，并全服聊天栏提示。
     *
     * <p>性能保护（多人同时 join 也只跑一个任务）：
     * <ul>
     *   <li>baseImage 已存在 → 直接跳过；</li>
     *   <li>{@code RUNNING} 集合按 mapId 去重：第二个进图者拿不到标记、只收到
     *       「正在生成中」的返回值，这里静默忽略，不会重复提交、不会重复广播；</li>
     *   <li>生成器本身是单线程执行器，扫描全部在后台线程，主线程只花几微秒做提交。</li>
     * </ul>
     * 生成失败（底图仍为空）时会在下一名玩家进图时自动重试。
     */
    private static void ensureBaseImagePreloaded(ServerLevel world, GameMap map) {
        try {
            if (map == null || map.mapId == null || map.baseImage != null) {
                return;
            }
            if (MapColorGenerator.isGenerating(map.mapId)) {
                return;
            }
            String error = MapColorGenerator.generateMapImage(map, world);
            if (error == null) {
                BrText.broadcast(world.getServer(), "正在后台预生成地图底图，请稍候...");
                BattleRoyaleMod.LOGGER.info("[BR-MAP-FIX2] 地图 {} 没有底图数据，玩家进入游戏维度触发后台自动预生成",
                        map.mapId);
            } else {
                BattleRoyaleMod.LOGGER.info("[BR-MAP-FIX2] 地图 {} 自动预生成未提交：{}", map.mapId, error);
            }
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.warn("[BR-MAP-FIX2] 自动预生成底图异常 mapId={}: {}",
                    map == null ? "?" : map.mapId, t.toString());
        }
    }

    /** 给管理员补发 loot_tool、chest_spawn_tool 与 spawn_tool（背包已有则不重复给）。 */
    private static void giveAdminTools(ServerPlayer player) {
        giveIfMissing(player, new ItemStack(ModItems.LOOT_TOOL));
        giveIfMissing(player, new ItemStack(ModItems.CHEST_SPAWN_TOOL));
        giveIfMissing(player, new ItemStack(ModItems.SPAWN_TOOL));
        player.displayClientMessage(BrText.of("已发放物资点工具、物资箱工具和出生岛工具"), false);
    }

    private static void giveIfMissing(ServerPlayer player, ItemStack stack) {
        if (!player.getInventory().contains(stack)) {
            player.getInventory().add(stack);
        }
    }

    /**
     * 等待阶段统一落点：出生岛圈选区域优先，其次是单点出生坐标，最后才是地图选区中心。
     * 这里不读取 TDM 红蓝出生点；红蓝点只由 TDM 进入 RUNNING 或复活时使用。
     */
    public static BlockPos matchLanding(GameMap map, ServerLevel world) {
        if (map.spawnAreaSet) {
            int minX = Math.min(map.spawnMinX, map.spawnMaxX);
            int maxX = Math.max(map.spawnMinX, map.spawnMaxX);
            int minZ = Math.min(map.spawnMinZ, map.spawnMaxZ);
            int maxZ = Math.max(map.spawnMinZ, map.spawnMaxZ);
            int cx = Math.floorDiv(minX + maxX, 2);
            int cz = Math.floorDiv(minZ + maxZ, 2);
            BlockPos areaSpot = findSafeSurface(world, cx, cz, minX, maxX, minZ, maxZ);
            if (areaSpot != null) {
                return areaSpot;
            }
        }
        if (map.spawnSet && !map.spawnAreaSet) {
            return new BlockPos(Mth.floor(map.spawnX), Mth.floor(map.spawnY), Mth.floor(map.spawnZ));
        }
        int minX = Math.min(map.minX, map.maxX);
        int maxX = Math.max(map.minX, map.maxX);
        int minZ = Math.min(map.minZ, map.maxZ);
        int maxZ = Math.max(map.minZ, map.maxZ);
        int cx = Math.floorDiv(minX + maxX, 2);
        int cz = Math.floorDiv(minZ + maxZ, 2);
        BlockPos center = findSafeSurface(world, cx, cz, minX, maxX, minZ, maxZ);
        if (center != null) {
            return center;
        }
        int y = Math.max(64, world.getMinBuildHeight() + 4);
        return new BlockPos(cx, y, cz);
    }

    /** 在指定范围内从中心向外找可站立的地表，避免落到边缘、虚空或方块内部。 */
    private static BlockPos findSafeSurface(ServerLevel world, int centerX, int centerZ,
                                            int minX, int maxX, int minZ, int maxZ) {
        int maxRadius = Math.max(Math.max(centerX - minX, maxX - centerX),
                Math.max(centerZ - minZ, maxZ - centerZ));
        for (int radius = 0; radius <= maxRadius; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
                        continue;
                    }
                    int x = centerX + dx;
                    int z = centerZ + dz;
                    if (x < minX || x > maxX || z < minZ || z > maxZ
                            || !world.hasChunk(x >> 4, z >> 4)) {
                        continue;
                    }
                    int y;
                    try {
                        y = world.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockPos floor = pos.below();
                    if (y > world.getMinBuildHeight() && y < world.getMaxBuildHeight() - 1
                            && world.getBlockState(floor).isFaceSturdy(world, floor, Direction.UP)
                            && world.getBlockState(floor).getFluidState().isEmpty()
                            && world.isEmptyBlock(pos) && world.isEmptyBlock(pos.above())) {
                        return pos;
                    }
                }
            }
        }
        return null;
    }

    /** 离开游戏维度时把重生点也送回目标世界，避免玩家在主世界死亡还被传回游戏维度重生。 */
    private static void resetSpawnToOverworld(ServerPlayer player, ServerLevel target) {
        try {
            player.setRespawnPosition(target.dimension(), target.getSharedSpawnPos(),
                    target.getSharedSpawnAngle(), false, true);
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.debug("重置玩家重生点失败: {}", t.toString());
        }
    }

    /**
     * 退出对局（/paimengmods br leave）时的排队清理：把该玩家从所有
     * "等维度生成 / 等落点区块就绪后自动传送" 的记录里拿掉，
     * 避免他回大厅之后维度恰好就绪、又被拽回游戏维度。只删记录，不做传送。
     */
    public static void cancelPendingEnter(UUID playerId) {
        if (playerId == null) {
            return;
        }
        PENDING_ENTERS.removeIf(pending -> playerId.equals(pending.playerId));
        MATCH_WAITERS.remove(playerId);
        for (Set<UUID> waiters : WAITERS.values()) {
            waiters.remove(playerId);
        }
        // [BR-COPY-PROGRESS] 退队 / 离线：他的复制进度条一并撤掉。
        releaseCopyBar(playerId);
    }

    /**
     * [BR-WORLD-FIX] 游戏维度实例有效性判定：实例非空、仍挂在某个服务器上、
     * 且没有处于我们主动标记的卸载 / 关服清理流程中。
     * 退出重进后如果 worlds 映射里残留半卸载状态的旧实例，按 key 查"存在"但不可用，
     * 玩家被原版直接放进去就会卡在"加载地形中"——所有传送 / 登录路径都先过这道检查。
     */
    private static boolean isInstanceAlive(ServerLevel world, ResourceKey<Level> key) {
        return world != null && world.getServer() != null && !UNLOADING.contains(key);
    }

    /**
     * [BR-WORLD-FIX] 强制卸载一个失效 / 半死的游戏维度实例（流程对齐
     * EditWorldManager.unloadEditWorld：撤票 → 落盘 → 从 server.levels 移除 → 关闭世界），
     * 供 enter() 在检测到旧实例无效时调用；调用方随后走正常重建流程。
     */
    private static void unloadGameWorld(MinecraftServer server, ServerLevel world) {
        ResourceKey<Level> key = world.dimension();
        UNLOADING.add(key);
        try {
            try {
                world.getChunkSource().removeTicketsOnClosing();
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.warn("强制卸载游戏维度 {} 时撤除区块票据失败", key.location(), t);
            }
            try {
                world.getChunkSource().save(true);
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.warn("强制卸载游戏维度 {} 时保存区块失败", key.location(), t);
            }
            if (server != null) {
                ((MinecraftServerAccessor) server).battleroyale$getWorlds().remove(key);
            }
            STORAGE_ROOTS.remove(key);
            try {
                world.close();
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.debug("强制卸载游戏维度 {} 时关闭世界：{}", key.location(), t.toString());
            }
        } finally {
            UNLOADING.remove(key);
        }
    }

    /**
     * [BR-RESET] 结算 / 强停后安全卸载全部游戏维度（主线程，MatchResetManager 调用）。
     *
     * <p>每个已挂载的游戏维度依次：滞留乘客兜底送回主世界（并恢复进入前模式）→
     * 清台账登记的死亡箱（方块 + 内容，不掉落）→ 收齐所有非玩家实体再逐个
     * {@code discard()}（掉落物 / 经验球 / 刷出来的 mob；先收集是为了避免
     * "边遍历实体视图边丢弃"的并发修改异常）→ 复用 {@link #unloadGameWorld}
     * 撤票 → {@code save(true)} → 摘除 → {@code close()}。
     *
     * <p>地图重置由 {@link com.paimeng.battleroyale.game.MatchResetManager} 在本方法卸载
     * 维度后异步删除 region / entities 文件；下一局正常进入时按模板重新复制区块数据。
     */
    public static void unloadMatchWorlds(MinecraftServer server) {
        if (server == null) {
            return;
        }
        MinecraftServerAccessor access = (MinecraftServerAccessor) server;
        var keys=List.of(java.util.Objects.requireNonNull(RoomManager.current().dimension));
        ServerLevel overworld = server.overworld();
        for (ResourceKey<Level> key : keys) {
            ServerLevel world = access.battleroyale$getWorlds().get(key);
            if (world == null) {
                continue;
            }
            // 安全兜底：leave() 正常应已撤空；仍有滞留玩家就先送回主世界并恢复模式。
            for (ServerPlayer passenger : List.copyOf(world.getPlayers(p -> true))) {
                try {
                    if (overworld != null) {
                        BlockPos spawn = overworld.getSharedSpawnPos();
                        teleportWithArrivalCheck(passenger, overworld, spawn.getX() + 0.5, spawn.getY(),
                                spawn.getZ() + 0.5, passenger.getYRot(), passenger.getXRot());
                        resetSpawnToOverworld(passenger, overworld);
                    }
                    com.paimeng.battleroyale.game.GameModeManager.INSTANCE.onLeaveGameWorld(passenger);
                } catch (RuntimeException | LinkageError e) {
                    InventoryIsolation.get(server).warn(passenger, "清场送出游戏维度失败", e);
                } finally {
                    recoverReturnedInventory(passenger);
                }
            }
            if(!world.players().isEmpty()) throw new IllegalStateException("尚有玩家未离开房间");
            // 死亡箱：按台账清掉方块和内容（不掉到地上）。
            try {
                com.paimeng.battleroyale.game.DeathChestManager.clearDeathChests(world);
                // [BR-LOOT/BR-AIRDROP 模块四 2] 本局刷出的物资箱 / 落地的空投箱同口径清除，
                // 台账坐标随之作废，下一局从干净地图重新开始。
                com.paimeng.battleroyale.game.LootSpawner.clearLootChests(world);
                com.paimeng.battleroyale.game.AirdropManager.clearAirdropBoxes(world);
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.warn("[BR-RESET] 清除死亡箱/物资箱/空投箱失败：{}", t.toString());
            }
            // 内存实体 / 掉落物：先收集再丢弃。
            try {
                List<Entity> junk = new ArrayList<>();
                for (Entity entity : world.getAllEntities()) {
                    if (!(entity instanceof Player)) {
                        junk.add(entity);
                    }
                }
                for (Entity entity : junk) {
                    try {
                        entity.discard();
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.warn("[BR-RESET] 清理游戏维度实体失败：{}", t.toString());
            }
            // 落盘并关闭实例（磁盘文件原样保留）。
            unloadGameWorld(server, world);
            BattleRoyaleMod.LOGGER.info("[BR-RESET] 游戏维度 {} 已安全卸载（实体/掉落物/死亡箱已清，磁盘文件稍后统一删除）",
                    key.location());
        }
        com.paimeng.battleroyale.game.DeathChestManager.clearTracking();
        // [BR-LOOT/BR-AIRDROP] 台账整体作废（卸载没覆盖到的维度也不留陈旧坐标记录）。
        com.paimeng.battleroyale.game.LootSpawner.clearTracking();
        com.paimeng.battleroyale.game.AirdropManager.clearTracking();
    }

    /** 将地图文件删除任务提交到游戏维度专用 IO 线程，不阻塞服务端主线程。 */
    public static void runWorldIo(Runnable task) {
        IO_EXECUTOR.execute(task);
    }

    /**
     * [BR-RESPAWN-SPEC] 原版死亡重生后兜底拉回本局游戏维度。
     * 调用者已经确认这是局内参赛者死亡；本方法只负责找到本局实例、传送到观战出生点，
     * 不改变游戏模式（由 GameModeManager 统一用 ServerPlayer#setGameMode 设置旁观）。
     */
    public static boolean restoreEliminatedSpectator(ServerPlayer player) {
        if (player == null || player.getServer() == null) {
            return false;
        }
        MatchTeam team = MatchTeamManager.current().teamOf(player.getUUID());
        if (team == null || team.getMapId() == null || team.getMapId().isBlank()) {
            return false;
        }
        MinecraftServer server = player.getServer();
        ResourceKey<Level> key = worldKey(team.getMapId());
        ServerLevel world = server.getLevel(key);
        GameMap map = MapManager.INSTANCE.getMap(team.getMapId());
        if (world == null || map == null || !isInstanceAlive(world, key)) {
            BattleRoyaleMod.LOGGER.warn("[BR-RESPAWN-SPEC] 无法恢复玩家 {}：游戏维度实例不存在或正在卸载，key={}",
                    player.getGameProfile().getName(), key.location());
            return false;
        }
        try {
            BlockPos target = matchLanding(map, world);
            player.teleportTo(world, target.getX() + 0.5, target.getY(), target.getZ() + 0.5,
                    player.getYRot(), player.getXRot());
            player.setRespawnPosition(world.dimension(), target, player.getYRot(), false, true);
            return true;
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.warn("[BR-RESPAWN-SPEC] 玩家 {} 拉回游戏维度失败：{}",
                    player.getGameProfile().getName(), t.toString());
            return false;
        }
    }

    /** 离开游戏维度，返回进入前的位置；成功返回 null，失败返回错误文案。 */
    public static String leave(ServerPlayer player) {
        ServerLevel current = (ServerLevel) player.level();
        if (!isGameWorld(current.dimension())) {
            recoverReturn(player);
            return "当前不在游戏维度里";
        }
        MapEditSession.ReturnPoint point = RETURNS.remove(player.getUUID());
        MinecraftServer server = player.getServer();
        ServerLevel overworld = server == null ? null : server.overworld();
        try {
            if (point != null && server != null) {
                ServerLevel target = server.getLevel(point.world());
                if (target == null) {
                    target = overworld;
                }
                if (target != null) {
                    teleportWithArrivalCheck(player, target, point.x(), point.y(), point.z(), point.yaw(), point.pitch());
                    resetSpawnToOverworld(player, target);
                    // [BR-GAMEMODE] 离开游戏维度：恢复进入前的游戏模式。
                    com.paimeng.battleroyale.game.GameModeManager.INSTANCE.onLeaveGameWorld(player);
                    return null;
                }
            }
            if (overworld != null) {
                BlockPos spawn = overworld.getSharedSpawnPos();
                teleportWithArrivalCheck(player, overworld, spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5,
                        player.getYRot(), player.getXRot());
                resetSpawnToOverworld(player, overworld);
                // [BR-GAMEMODE] 回主世界同样恢复原模式（结算/强停后的统一路径）。
                com.paimeng.battleroyale.game.GameModeManager.INSTANCE.onLeaveGameWorld(player);
                return null;
            }
            return "主世界不可用，暂时无法离开";
        } catch (RuntimeException | LinkageError e) {
            InventoryIsolation.get(server).warn(player, "离开游戏维度失败", e);
            if (!isGameWorld(player.level().dimension())) {
                recoverReturn(player);
                return null;
            }
            return "离开游戏维度失败：" + e.getMessage();
        } finally {
            recoverReturnedInventory(player);
        }
    }

    /** 已在大厅时补做离局处理，模式操作失败也不影响背包返还。 */
    public static void recoverReturn(ServerPlayer player) {
        if (isGameWorld(player.level().dimension())) return;
        try {
            GameModeManager.INSTANCE.onLeaveGameWorld(player);
        } catch (RuntimeException | LinkageError e) {
            InventoryIsolation.get(player.getServer()).warn(player, "返回后恢复游戏模式失败", e);
        } finally {
            recoverReturnedInventory(player);
        }
    }

    private static void recoverReturnedInventory(ServerPlayer player) {
        MinecraftServer server = player.getServer();
        if (server == null) return;
        InventoryIsolation isolation = InventoryIsolation.get(server);
        try {
            isolation.onLeaveMatch(player);
        } catch (RuntimeException | LinkageError e) {
            isolation.warn(player, "离局背包处理失败，交给落地检查", e);
        }
    }

    // ==================================================================
    // 重建
    // ==================================================================

    /**
     * 删除游戏维度的落盘数据并重新复制源存档区块（用于修复「复制了 0 个文件、
     * 维度里全是虚空」的旧数据）。删除与复制都在后台线程执行，不卡主线程；
     * 世界当前还在服务器里加载着时不允许删，需要先退出存档（单人）或重启服务器。
     * 返回 null = 已受理（进度走玩家消息）；返回非空 = 前置校验失败。
     */
    public static String rebuild(ServerPlayer player, String mapId) {
        MinecraftServer server = player.getServer();
        if (server == null) {
            return "服务器尚未就绪";
        }
        GameMap map = MapManager.INSTANCE.getMap(mapId);
        if (map == null) {
            return "地图不存在：" + mapId;
        }
        ResourceKey<Level> key = previewKey(mapId);
        if (server.getLevel(key) != null) {
            return "游戏维度还在加载中，删不掉旧数据。请先 manager game leave，退出存档重进后再执行 rebuild。";
        }
        if (PREPARING.contains(key)) {
            return "该地图的游戏维度正在后台生成，请等它完成后再 rebuild。";
        }
        Path root = dimensionRoot(server, key);
        STORAGE_ROOTS.remove(key);
        UUID playerId = player.getUUID();
        if (!Files.exists(root)) {
            // 没有旧数据，直接走正常进入流程（后台生成）。
            return enter(player, mapId);
        }
        player.displayClientMessage(BrText.of("正在后台删除游戏维度旧数据并重新复制区块（不会卡住游戏）……"), false);
        IO_EXECUTOR.execute(() -> {
            String error = null;
            try {
                deleteTree(root);
                BattleRoyaleMod.LOGGER.info("已删除游戏维度旧数据：{}", root);
            } catch (IOException e) {
                error = "删除旧维度数据失败：" + e;
            }
            final String fError = error;
            server.execute(() -> {
                if (!server.isRunning()) {
                    return;
                }
                ServerPlayer p = server.getPlayerList().getPlayer(playerId);
                if (p == null) {
                    return;
                }
                if (fError != null) {
                    p.displayClientMessage(BrText.of(fError), false);
                    return;
                }
                String err = enter(p, mapId);
                if (err != null) {
                    p.displayClientMessage(BrText.of("重建后进入失败：" + err), false);
                }
            });
        });
        return null;
    }

    // ==================================================================
    // 出生点
    // ==================================================================

    /** 把玩家当前所在位置设为所在游戏维度的出生点并写回 JSON；成功返回 null。 */
    public static String setSpawnHere(ServerPlayer player) {
        GameMap map = mapForWorld(player.level().dimension());
        if (map == null) {
            return "只能在游戏维度里设置出生点，先执行 /paimengmods manager game enter <mapId>";
        }
        map.spawnX = player.getX();
        map.spawnY = player.getY();
        map.spawnZ = player.getZ();
        map.spawnSet = true;
        MapManager.INSTANCE.saveMap(map);
        try {
            ((net.minecraft.server.level.ServerLevel) player.level()).setDefaultSpawnPos(player.blockPosition(), player.getYRot());
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.debug("设置维度出生点失败（不影响地图 JSON 保存）: {}", t.toString());
        }
        BattleRoyaleMod.LOGGER.info("地图 {} 出生点已保存：({}, {}, {})",
                map.mapId, map.spawnX, map.spawnY, map.spawnZ);
        return null;
    }

    // ==================================================================
    // 主线程 tick：就绪检查 + 边界软约束
    // ==================================================================

    /** 每 tick 由 MinecraftServerMixin 在主线程驱动：先进入就绪传送，再做选区边界检查，最后画光柱。 */
    public static void tick(MinecraftServer server) {
        currentServer = server;
        tickCopySessions();
        tickPendingEnters(server);
        tickBoundary(server);
        tickMarkers(server);
    }

    /** 给游戏维度里手持出生岛/物资点工具的管理员画 END_ROD 光柱。 */
    private static void tickMarkers(MinecraftServer server) {
        for (ServerLevel world : server.getAllLevels()) {
            ResourceKey<Level> key = world.dimension();
            if (!isGameWorld(key)) {
                continue;
            }
            GameMap map = mapForWorld(key);
            if (map == null) {
                continue;
            }
            for (ServerPlayer player : world.getPlayers(p -> true)) {
                try {
                    MapEditMarker.tickGame(player, world, map);
                } catch (Throwable t) {
                    BattleRoyaleMod.LOGGER.debug("游戏维度光柱标记失败: {}", t.toString());
                }
            }
        }
    }

    /** 等出生点区块升到 FULL（或超时兜底）后才把排队玩家传送进维度。 */
    private static void tickPendingEnters(MinecraftServer server) {
        int batch = PENDING_ENTERS.size();
        for (int i = 0; i < batch; i++) {
            PendingEnter pending = PENDING_ENTERS.poll();
            if (pending == null) {
                return;
            }
            ServerLevel world = server.getLevel(pending.key);
            ServerPlayer player = server.getPlayerList().getPlayer(pending.playerId);
            // [BR-WORLD-FIX] 等待期间世界实例可能已被关服/重建流程卸载：按有效性判定，
            // 半死实例同样视为丢失，取消传送并提示，不等区块、不传送。
            if (!isInstanceAlive(world, pending.key)) {
                if (player != null) {
                    player.displayClientMessage(BrText.of("游戏维度实例已丢失，传送取消，请重新执行 enter。"), false);
                }
                continue;
            }
            if (player == null || !player.isAlive()) {
                continue; // 玩家已退出/死亡，静默放弃
            }
            if (player.level().dimension().equals(pending.key)) {
                continue; // 期间已通过别的途径进来了
            }
            BlockPos landing = pending.landing;
            ChunkPos chunkPos = new ChunkPos(landing);
            net.minecraft.world.level.chunk.ChunkAccess chunk = world.getChunkSource().getChunk(chunkPos.x, chunkPos.z, ChunkStatus.FULL, false);
            boolean ready = chunk != null && chunk.getStatus().isOrAfter(ChunkStatus.FULL);
            boolean timeout = System.currentTimeMillis() >= pending.deadlineMs;
            if (!ready && !timeout) {
                PENDING_ENTERS.add(pending); // 未就绪：放回队尾，下 tick 再查
                continue;
            }
            try {
                world.getChunkSource().removeRegionTicket(
                        GAME_SPAWN_TICKET, chunkPos, GAME_SPAWN_TICKET_LEVEL, chunkPos);
            } catch (Throwable ignored) {
            }
            if (!ready) {
                BattleRoyaleMod.LOGGER.warn("游戏维度出生点区块等待超时（{} 秒），仍然传送玩家：mapId={}，区块 {} {}",
                        ENTER_WAIT_TIMEOUT_MS / 1000, pending.map.mapId, chunkPos.x, chunkPos.z);
            }
            BattleRoyaleMod.LOGGER.info("游戏维度加载完成，允许玩家进入：mapId={}，玩家={}，区块 {} {}，状态={}，等待 {}ms",
                    pending.map.mapId, player.getName().getString(), chunkPos.x, chunkPos.z,
                    chunk == null ? "未加载" : chunk.getStatus().toString(),
                    System.currentTimeMillis() - pending.createdAtMs);
            if (pending.match) {
                doMatchTeleport(player, world, pending.map);
            } else {
                doTeleport(player, world, pending.map);
            }
            // [BR-COPY-PROGRESS] 传送进维度成功：他的复制进度条使命完成，立即撤掉。
            releaseCopyBar(pending.playerId);
        }
    }

    // ==================================================================
    // 选区边界软约束（每 tick 检查，超出即静默传送回边界内）
    // ==================================================================

    /**
     * 每 tick 遍历所有游戏维度里的玩家：
     * <ul>
     *   <li>坐标在选区内（允许 [minX+1, maxX-1] × [minZ+1, maxZ-1]）——跳过；</li>
     *   <li>超出选区——用 Mth.clamp 求出边界内最近位置并传送回去，
     *       Y 坐标保持不变（不 clamp Y，避免玩家被卡进地里）；</li>
     *   <li>全程静默，不给玩家任何提示消息。</li>
     * </ul>
     */
    private static void tickBoundary(MinecraftServer server) {
        for (ServerLevel world : server.getAllLevels()) {
            ResourceKey<Level> key = world.dimension();
            if (!isGameWorld(key)) {
                continue;
            }
            List<ServerPlayer> players = world.getPlayers(p -> true);
            if (players.isEmpty()) {
                continue;
            }
            GameMap map = mapForWorld(key);
            if (map == null) {
                continue;
            }
            int minX = Math.min(map.minX, map.maxX) + BOUNDARY_MARGIN;
            int maxX = Math.max(map.minX, map.maxX) - BOUNDARY_MARGIN;
            int minZ = Math.min(map.minZ, map.maxZ) + BOUNDARY_MARGIN;
            int maxZ = Math.max(map.minZ, map.maxZ) - BOUNDARY_MARGIN;
            if (minX > maxX || minZ > maxZ) {
                continue; // 选区过窄（宽/高不足 3 格），不做约束
            }
            for (ServerPlayer player : players) {
                // [BR-PLANE-BOUNDS] 航线阶段被坐标锁定在飞机上的玩家放行：
                // 航线端点现在外延到选区外（PUBG 式进场/离场），每 tick 往回拽会
                // 和 FlightManager 的坐标锁定互相拉扯，导致机上玩家来回瞬移。
                if (RoomManager.call(player, () -> FlightManager.current().isPlaneLocked(player.getUUID()))) {
                    continue;
                }
                double x = player.getX();
                double z = player.getZ();
                if (x >= minX && x <= maxX && z >= minZ && z <= maxZ) {
                    continue; // 在选区内：跳过
                }
                double clampedX = Mth.clamp(x, minX, maxX);
                double clampedZ = Mth.clamp(z, minZ, maxZ);
                try {
                    player.teleportTo(world, clampedX, player.getY(), clampedZ,
                            player.getYRot(), player.getXRot());
                } catch (Throwable t) {
                    BattleRoyaleMod.LOGGER.warn("把玩家 {} 推回选区边界失败：{}",
                            player.getName().getString(), t.toString());
                }
            }
        }
    }

    /** 等待出生点区块就绪后传送的玩家。 */
    private static final class PendingEnter {
        final UUID playerId;
        final ResourceKey<Level> key;
        final GameMap map;
        /** true = 开局传送玩家：落地出生岛/地图中心，不发管理员工具。 */
        final boolean match;
        /** 落点区块判定用的水平位置（Y 在传送时按当时已加载的区块重算）。 */
        final BlockPos landing;
        final long createdAtMs = System.currentTimeMillis();
        final long deadlineMs = createdAtMs + ENTER_WAIT_TIMEOUT_MS;

        PendingEnter(UUID playerId, ResourceKey<Level> key, GameMap map, boolean match, BlockPos landing) {
            this.playerId = playerId;
            this.key = key;
            this.map = map;
            this.match = match;
            this.landing = landing;
        }
    }

    // ==================================================================
    // 关服清理
    // ==================================================================

    /**
     * 服务器关闭：把游戏维度里的玩家送回主世界、撤除全部区块票据、保存并关闭世界实例，
     * 最后清空所有静态集合。
     *
     * <p>[BR-WORLD-FIX] 退出重进"主世界错载游戏维度区块 + 卡加载地形"的防线：
     * <ol>
     *   <li>先把所有游戏维度键标进 {@code UNLOADING}：此后任何 enter / 传送 / 登录校验
     *       都会把这里的实例判为无效，不可能再把玩家塞进正在关闭的世界；</li>
     *   <li>玩家两遍撤空（第二遍兜住第一遍传送失败的漏网者），保证玩家数据随后落盘时
     *       Dimension 记的是主世界；</li>
     *   <li>{@code removeTicketsOnClosing()} 撤掉 GAME_SPAWN_TICKET 等全部票据，
     *       再 {@code save(true)} 强制刷盘，然后才从 {@code server.levels} 映射移除，
     *       最后 {@code world.close()} 关掉区块 IO ——顺序不能反，close 会停掉存储句柄；</li>
     *   <li>finally 里清空包括 STORAGE_ROOTS / KEYS 在内的全部静态集合：
     *       DimensionTypeMixin 的存储目录重定向按这些表查，残留旧存档路径会污染下一个会话。</li>
     * </ol>
     */
    public static void onServerStopping() {
        // [BR-MTR-LOAD] 关服：MTR 的 Main 会随之停止，这里只丢弃本模组持有的登记引用。
        MtrRuntimeLoader.onServerStopping();
        MinecraftServer server = currentServer;
        try {
            if (server != null) {
                MinecraftServerAccessor access = (MinecraftServerAccessor) server;
                Map<ResourceKey<Level>, ServerLevel> worlds = access.battleroyale$getWorlds();
                List<ResourceKey<Level>> gameKeys = new ArrayList<>();
                for (ResourceKey<Level> key : new HashSet<>(worlds.keySet())) {
                    if (isGameWorld(key)) {
                        gameKeys.add(key);
                    }
                }
                UNLOADING.addAll(gameKeys);
                ServerLevel overworld = server.overworld();
                for (ResourceKey<Level> key : gameKeys) {
                    ServerLevel world = worlds.get(key);
                    if (world == null) {
                        continue;
                    }
                    if (overworld != null) {
                        BlockPos spawn = overworld.getSharedSpawnPos();
                        for (int pass = 0; pass < 2; pass++) {
                            List<ServerPlayer> inside = world.getPlayers(p -> true);
                            if (inside.isEmpty()) {
                                break;
                            }
                            for (ServerPlayer passenger : new ArrayList<>(inside)) {
                                try {
                                    teleportWithArrivalCheck(passenger, overworld, spawn.getX() + 0.5, spawn.getY(),
                                            spawn.getZ() + 0.5, passenger.getYRot(), passenger.getXRot());
                                    // 玩家数据随后落盘：Dimension/重生点都记为主世界，
                                    // 下次开服登录不会再报 Unknown respawn dimension。
                                    resetSpawnToOverworld(passenger, overworld);
                                    // [BR-GAMEMODE] 关服兜底：把进维度前的模式写回玩家数据。
                                    com.paimeng.battleroyale.game.GameModeManager.INSTANCE
                                            .onLeaveGameWorld(passenger);
                                } catch (RuntimeException | LinkageError e) {
                                    InventoryIsolation.get(server).warn(passenger, "关服送出游戏维度失败", e);
                                } finally {
                                    recoverReturnedInventory(passenger);
                                }
                            }
                        }
                        int left = world.getPlayers(p -> true).size();
                        if (left > 0) {
                            BattleRoyaleMod.LOGGER.warn("游戏维度 {} 关服撤人后仍残留 {} 名玩家（保存其数据时可能被维度校验兜底）",
                                    key.location(), left);
                        }
                    }
                    try {
                        world.getChunkSource().removeTicketsOnClosing();
                    } catch (Throwable t) {
                        BattleRoyaleMod.LOGGER.warn("关服时撤除游戏维度 {} 的区块票据失败", key.location(), t);
                    }
                    try {
                        world.getChunkSource().save(true);
                    } catch (Throwable t) {
                        BattleRoyaleMod.LOGGER.warn("关服时保存游戏维度 {} 失败", key.location(), t);
                    }
                    // save(true) 完成后才移除实例：先落盘、后失联（数据一致性优先）。
                    worlds.remove(key);
                    try {
                        world.close();
                    } catch (Throwable t) {
                        BattleRoyaleMod.LOGGER.debug("关服时关闭游戏维度 {}：{}", key.location(), t.toString());
                    }
                }
            }
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.warn("关服时清理游戏维度失败", t);
        } finally {
            // [BR-INVISO] 关服收尾（必须在上面撤人返还循环之后）：内存台账最终落盘
            // 并清空——账随存档走，换存档重进时由 load 按各自目录的文件恢复。
            if (server != null) InventoryIsolation.get(server).onServerStopping(server);
            // [BR-WORLD-FIX] 全部静态集合彻底清空：任何一条残留都可能把上一个会话的
            // 强引用/路径带进下一个会话（单人档"退出到标题再进"是同一 JVM 换 server 实例，
            // static 是唯一跨会话的东西）。
            RoomManager.shutdown();
            RETURNS.clear();
            PENDING_ENTERS.clear();
            PREPARING.clear();
            WAITERS.clear();
            MATCH_WAITERS.clear();
            // [BR-COPY-PROGRESS] 关服收尾：所有复制进度条会话立即清干净，不留到下一个会话。
            for (ResourceKey<Level> copyKey : new ArrayList<>(COPY_SESSIONS.keySet())) {
                dropCopySession(copyKey);
            }
            MapEditSession.SPAWN_SELECTIONS.clear();
            UNLOADING.clear();
            STORAGE_ROOTS.clear();
            KEYS.clear();
            // [BR-RESET] 死亡箱台账同理：跨会话残留会把旧坐标带进新存档。
            com.paimeng.battleroyale.game.DeathChestManager.clearTracking();
            currentServer = null;
        }
    }

    /**
     * [BR-WORLD-FIX] 登录维度校验（由 {@code PlayerManagerMixin} 在
     * {@code PlayerList.placeNewPlayer} 最开始调用）。
     *
     * <p>原版在创建 ServerPlayer 时就按存档里的 Dimension 键 {@code server.getLevel(key)}
     * 绑定落点世界：键查不到时原版会打警告并回主世界，但**查到一个半死实例**
     * （卸载中 / 失去服务器引用）时它照用不误——玩家被塞进正在关闭的世界，
     * 客户端表现为主世界界面却一直收不到有效区块、卡在"加载地形中"。
     * 这里在玩家真正入场前做最后校验：
     * <ul>
     *   <li>当前绑定维度是 battleroyale_game:/battleroyale_edit: 且实例无效
     *       → 强制改绑主世界出生点；</li>
     *   <li>重生点指向同类失效维度 → 重生点一并重置为主世界出生点，
     *       避免死亡后又被原版丢回死维度。</li>
     * </ul>
     */
    public static void validateLoginPlayer(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null) {
            return;
        }
        try {
            ServerLevel overworld = server.overworld();
            if (overworld == null) {
                return;
            }
            Level bound = player.level();
            ResourceKey<Level> boundKey = bound == null ? null : bound.dimension();
            if (boundKey != null && (isGameWorld(boundKey) || EditWorldManager.isEditWorld(boundKey))) {
                ServerLevel boundWorld = bound instanceof ServerLevel sl ? sl : null;
                if (!isInstanceAlive(boundWorld, boundKey) || boundWorld.getServer() != server || !RoomManager.validLogin(player,boundKey)) {
                    BlockPos spawn = overworld.getSharedSpawnPos();
                    player.setServerLevel(overworld);
                    player.moveTo(spawn.getX() + 0.5, spawn.getY(), spawn.getZ() + 0.5,
                            player.getYRot(), player.getXRot());
                    player.setRespawnPosition(Level.OVERWORLD, spawn, 0f, false, true);
                    BattleRoyaleMod.LOGGER.warn("[GameWorld] 玩家 {} 登录时绑定的维度 {} 实例已失效，强制改绑主世界",
                            player.getName().getString(), boundKey.location());
                    return;
                }
            }
            ResourceKey<Level> respawnKey = player.getRespawnDimension();
            if (respawnKey != null && (isGameWorld(respawnKey) || EditWorldManager.isEditWorld(respawnKey))
                    && !isInstanceAlive(server.getLevel(respawnKey), respawnKey)) {
                BlockPos spawn = overworld.getSharedSpawnPos();
                player.setRespawnPosition(Level.OVERWORLD, spawn, 0f, false, true);
                BattleRoyaleMod.LOGGER.warn("[GameWorld] 玩家 {} 的重生点指向已卸载维度 {}，已重置为主世界出生点",
                        player.getName().getString(), respawnKey.location());
            }
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.warn("登录维度校验异常（忽略，按原版流程继续）: {}", t.toString());
        }
    }

    private static void notifyPlayers(MinecraftServer server, Set<UUID> playerIds, String message) {
        for (UUID id : playerIds) {
            ServerPlayer p = server.getPlayerList().getPlayer(id);
            if (p != null) {
                p.displayClientMessage(BrText.of(message), false);
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            List<Path> files = paths.sorted(Comparator.reverseOrder()).toList();
            for (Path file : files) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static MinecraftServer server() {
        return currentServer;
    }
}
