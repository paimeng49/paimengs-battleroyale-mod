package com.paimeng.battleroyale.map;

import java.util.ArrayList;
import java.util.List;

/** 一张可编辑的大逃杀地图。字段保持公开，便于 Gson 直接读写。 */
public class GameMap {
    public String mapId = "default";
    public String displayName = "默认地图";
    public int minX = -128;
    public int minZ = -128;
    public int maxX = 128;
    public int maxZ = 128;
    public List<LootPoint> lootPoints = new ArrayList<>();
    /** 工具标记的具体箱子坐标；与用于地图显示的 lootPoints 完全分离。 */
    public List<ManualLootSpawn> manualLootSpawns = new ArrayList<>();
    public double zoneCenterX;
    public double zoneCenterZ;
    /** 是否指定过毒圈初始圆心（false = 使用选区中心）。 */
    public boolean zoneCenterSet = false;
    /**
     * 毒圈阶段配置（模块一）：每阶段的等待秒数 / 缩圈秒数 / 目标半径 / 圈外淘汰时间（秒）。
     * 空 = 该地图没配过，{@code ZoneManager} 用按选区缩放的默认阶段表兜底。
     */
    public List<ZonePhaseConfig> zonePhases = new ArrayList<>();
    /**
     * [r148 TTK 模型] 地图级「圈外淘汰时间」（秒，double）：不打包的玩家在圈外，
     * 从满血掉到 0（被毒圈淘汰）需要的秒数。运行期按
     * {@code damagePerSecond = player.getMaxHealth() / 本值} 反推每秒伤害，
     * 有额外血量上限的玩家按实际最大生命值算（血多扛得久，节奏一致）。
     * 默认 250 秒（对应示例配置第 1 阶段）。
     * {@code zone.ZoneManager.ZoneRuntime} 每秒把反推出的小数伤害累加进每玩家独立的
     * 伤害池，攒满 1 点才真扣 1 点血、零头留在池子里滚下一秒——原版的受击无敌帧
     * 因此吞不掉小数伤害（直接 hurt(0.08) 会被无敌帧整段丢掉）。
     *
     * <p>优先级：某个阶段单独配了 &gt; 0 的 {@code zoneTtkSeconds}（阶段字段，
     * 见 {@link ZonePhaseConfig}）时以阶段值为准；阶段填 0 = 跟随这张地图的全局值。
     *
     * <p>旧地图 JSON 里按"每秒伤害"设计的 {@code zoneDamagePerSecond} / {@code damage}
     * 字段<b>不再被读取</b>（数值口径不同，误读会让毒圈瞬间致死）：缺字段时 Gson
     * 保留初始值 250，读盘 / 落盘 / 收包都过 {@link #normalizeZoneTtk()}
     * （坏值夹回 {@value #MIN_ZONE_TTK_SECONDS} ~ {@value #MAX_ZONE_TTK_SECONDS} 秒）。
     */
    public double zoneTtkSeconds = DEFAULT_ZONE_TTK_SECONDS;
    /**
     * [BR-FLIGHT-SPEED] 飞机水平速度（格/tick）：不同地图尺寸不同，小图必须能调慢。
     * 旧地图 JSON 没有这个字段时 Gson 保留字段初始值 4.0；读盘 / 落盘前都会过一遍
     * {@link #normalizeFlightSpeed()}，坏值（NaN / 越界）一律夹回 0.5 ~ 20.0。
     */
    public double flightSpeed = 4.0;
    /**
     * [BR-MATCHTEAM 模块一] 本局允许的最大队伍数（2~25，默认 25）。
     * 决定动态人数上限（maxTeams × maxTeamSize）与 MatchTeam 分配校验；
     * WAITING 阶段的自动开局门槛已由独立队伍数改为
     * {@link #requiredPlayersToStart}（等待区总人数，管理员强制开局除外）。
     */
    public int maxRooms = 1;
    public transient int runningRooms;
    public int maxTeams = DEFAULT_MAX_TEAMS;
    /**
     * [BR-WARMUP-CFG] 热身（PREPARING 准备阶段）倒计时秒数：10 ~ 1800，默认 300。
     * 自动开局与管理员强开都读取本值，替换旧版写死的 300 秒。
     * 读盘 / 落盘 / 收编辑包都过 {@link #normalizeMatchLimits()}（坏值夹回区间）。
     */
    public int warmupSeconds = DEFAULT_WARMUP_SECONDS;
    /**
     * [BR-WARMUP-CFG] 自动开启热身倒计时的最低等待人数门槛（默认 16）。
     * 等待区总人数 ≥ 本值即进入 PREPARING 并起倒计时；恒被治理为
     * ≥ 1 且不大于 {@link #getMaxPlayers()}（填超了自动钳回总上限）。
     * 管理员 {@code manager start} 强制开局无视本门槛。
     */
    public int requiredPlayersToStart = DEFAULT_REQUIRED_PLAYERS_TO_START;
    /**
     * [BR-REDZONE 模块一] 轰炸区半径（格，20 ~ 150，默认 50）。
     * 服务端 {@code zone.RedZoneManager} 选点时按此半径做弱排水与炸弹散布，
     * 客户端地图红圈图层也画这个半径。读盘 / 落盘 / 收编辑包都过
     * {@link #normalizeMatchLimits()}（坏值夹回区间）。
     */
    public int redZoneRadius = DEFAULT_RED_ZONE_RADIUS;
    /**
     * [BR-REDZONE 模块一] 轰炸区触发间隔（秒，30 ~ 600，默认 120）。
     * RUNNING 阶段每次间隔跑满触发一轮 30 秒轰炸；填 0 以下按默认值处理。
     */
    public int redZoneIntervalSeconds = DEFAULT_RED_ZONE_INTERVAL_SECONDS;
    /**
     * [BR-MATCHTEAM 模块一] 每队最大人数（1~4，默认 4）。
     * 开局匹配（补位 / 合并 / 新建队）全部按这个上限执行。
     */
    public int maxTeamSize = DEFAULT_MAX_TEAM_SIZE;
    public int teamLimit = 4;
    /**
     * [BR-LOOT 模块一] 普通物资池。配置语法：
     * <ul>
     *   <li>{@code ||} 分隔互不相关的物资组；</li>
     *   <li>{@code |and|} 分隔同一组内必须一起刷出的物品；</li>
     *   <li>单个物品可携带 NBT：{@code tacz:gun{GunId:"tacz:ak47"}}；</li>
     *   <li>可在末尾追加数量：{@code minecraft:arrow{...} 30}。</li>
     * </ul>
     */
    public String lootPool = "";
    /** [BR-AIRDROP 模块三] 空投物资池，语法同 {@link #lootPool}。 */
    public String airdropLootPool = "";
    /** 单张地图正常物资箱上限；达到上限后本局不再刷新。 */
    public int maxLootBoxes = DEFAULT_MAX_LOOT_BOXES;
    /** 单局空投上限。 */
    public int maxAirdrops = DEFAULT_MAX_AIRDROPS;
    /** 触发空投的毒圈阶段（1 基）。默认第 2、4 阶段。 */
    public List<Integer> airdropStages = new ArrayList<>(List.of(2, 4));
    /** 导入存档的根目录；源存档只读，不会被复制或修改。 */
    public String sourceArchivePath = "";
    /** 地图封面相对于 maps 目录的路径。 */
    public String coverImagePath = "";
    /** 游戏维度出生点；spawnSet=false 时进入走选区中心。 */
    public double spawnX = 0;
    public double spawnY = 64;
    public double spawnZ = 0;
    public boolean spawnSet = false;
    /** 出生岛区域（spawn_tool 在游戏维度圈选）；spawnAreaSet=false 时开局传送到地图中心。 */
    public int spawnMinX = 0;
    public int spawnMinZ = 0;
    public int spawnMaxX = 0;
    public int spawnMaxZ = 0;
    public boolean spawnAreaSet = false;
    /**
     * 服务端异步预生成的小地图底图（MapColorGenerator 生成完毕后发布）。
     * transient：只存服务端内存，Gson 序列化会跳过它，不进 JSON、不进任何网络包。
     */
    public transient volatile MapBaseImage baseImage;

    public GameMap copy() {
        GameMap copy = new GameMap();
        copy.mapId = mapId;
        copy.displayName = displayName;
        copy.minX = minX;
        copy.minZ = minZ;
        copy.maxX = maxX;
        copy.maxZ = maxZ;
        copy.lootPoints = lootPoints == null ? new ArrayList<>() : new ArrayList<>(lootPoints);
        copy.manualLootSpawns = new ArrayList<>();
        if (manualLootSpawns != null) {
            for (ManualLootSpawn spawn : manualLootSpawns) {
                if (spawn != null) {
                    copy.manualLootSpawns.add(new ManualLootSpawn(spawn.x, spawn.y, spawn.z));
                }
            }
        }
        copy.zoneCenterX = zoneCenterX;
        copy.zoneCenterZ = zoneCenterZ;
        copy.zoneCenterSet = zoneCenterSet;
        List<ZonePhaseConfig> phases = new ArrayList<>();
        if (zonePhases != null) {
            for (ZonePhaseConfig phase : zonePhases) {
                // [r131 索引防错位] null 空洞用默认值占位、原位保留：
                // 压缩列表会让副本的 config[1] 顶替 config[0]（白圈小一档），
                // 编辑面板解引用 null 也会直接崩。
                phases.add(phase == null ? new ZonePhaseConfig() : phase.copy());
            }
        }
        copy.zonePhases = phases;
        // [r148 TTK 模型] 地图级圈外淘汰时间（秒，double）随副本一起走。
        copy.zoneTtkSeconds = zoneTtkSeconds;
        copy.flightSpeed = flightSpeed;
        copy.runningRooms = runningRooms;
        copy.maxTeams = maxTeams;
        copy.maxTeamSize = maxTeamSize;
        // [BR-WARMUP-CFG] 热身倒计时与开局人数门槛随副本一起走。
        copy.warmupSeconds = warmupSeconds;
        copy.requiredPlayersToStart = requiredPlayersToStart;
        // [BR-REDZONE 模块一] 轰炸区配置随副本一起走。
        copy.maxBotFill = maxBotFill;
        copy.copyMode(this);
        copy.copyTeamSpawns(this);
        copy.copyShopPoints(this);
        copy.copyAssaultRoutes(this);
        copy.copyWeather(this);
        copy.botWaveIntervalSeconds = botWaveIntervalSeconds; // [BR-BOT-WAVE]
        copy.redZoneRadius = redZoneRadius;
        copy.redZoneIntervalSeconds = redZoneIntervalSeconds;
        copy.maxRooms = maxRooms;
        copy.teamLimit = teamLimit;
        copy.lootPool = lootPool;
        copy.airdropLootPool = airdropLootPool;
        copy.maxLootBoxes = maxLootBoxes;
        copy.maxAirdrops = maxAirdrops;
        copy.airdropStages = airdropStages == null ? new ArrayList<>() : new ArrayList<>(airdropStages);
        copy.sourceArchivePath = sourceArchivePath;
        copy.coverImagePath = coverImagePath;
        copy.spawnX = spawnX;
        copy.spawnY = spawnY;
        copy.spawnZ = spawnZ;
        copy.spawnSet = spawnSet;
        copy.spawnMinX = spawnMinX;
        copy.spawnMinZ = spawnMinZ;
        copy.spawnMaxX = spawnMaxX;
        copy.spawnMaxZ = spawnMaxZ;
        copy.spawnAreaSet = spawnAreaSet;
        // 底图不可变，浅拷贝共享引用即可（也不会被 Gson / 网络包带上）。
        copy.baseImage = baseImage;
        return copy;
    }

    /** [BR-FLIGHT-SPEED] 合法速度区间：0.5 ~ 20 格/tick（防 0 除零、防飞出大气层）。 */
    public static final double MIN_FLIGHT_SPEED = 0.5;
    public static final double MAX_FLIGHT_SPEED = 20.0;
    public static final double DEFAULT_FLIGHT_SPEED = 4.0;

    /**
     * [r148 TTK 模型] 圈外淘汰时间（<b>double，支持小数</b>，单位秒）：
     * 默认 250 秒（示例配置第 1 阶段），合法区间 1 ~ 3600 秒。
     * 下限 1 秒 = 一秒带走满血玩家（20 点/秒），再短没有意义；
     * 上限 3600 秒 = 一小时毒不死，防呆手滑多打一个 0。
     * 阶段值与地图全局值共用同一套治理口径（{@link ZonePhaseConfig}）。
     */
    public static final double DEFAULT_ZONE_TTK_SECONDS = 250.0;
    public static final double MIN_ZONE_TTK_SECONDS = 1.0;
    public static final double MAX_ZONE_TTK_SECONDS = 3600.0;

    /**
     * [r148 TTK 模型] 把 {@link #zoneTtkSeconds} 治理成合法值：
     * 缺字段（旧 JSON）/ 手改越界 / NaN / 负数一律夹回 1 ~ 3600，坏值回落到默认 250。
     * 读盘、落盘、收编辑包时都调用（和 normalizeFlightSpeed 同一套姿势）。
     */
    public void normalizeZoneTtk() {
        if (!Double.isFinite(zoneTtkSeconds) || zoneTtkSeconds < MIN_ZONE_TTK_SECONDS) {
            zoneTtkSeconds = DEFAULT_ZONE_TTK_SECONDS;
        }
        zoneTtkSeconds = Math.min(MAX_ZONE_TTK_SECONDS,
                Math.max(MIN_ZONE_TTK_SECONDS, zoneTtkSeconds));
    }

    /**
     * [BR-FLIGHT-SPEED] 把 flightSpeed 治理成合法值：
     * 缺字段（旧 JSON）/ 0 / NaN / 负数 / 离谱大值一律夹回安全区间，
     * 完全没配过时取默认 4.0。读写地图 JSON、收保存包时都调用。
     */
    public void normalizeFlightSpeed() {
        if (!Double.isFinite(flightSpeed) || flightSpeed <= 0.0) {
            flightSpeed = DEFAULT_FLIGHT_SPEED;
        }
        flightSpeed = Math.min(MAX_FLIGHT_SPEED, Math.max(MIN_FLIGHT_SPEED, flightSpeed));
    }

    /** [BR-MATCHTEAM] maxTeams 合法区间与默认值（2~25，PUBG 标准 25 队）。 */
    public static final int MIN_MAX_TEAMS = 2;
    public static final int MAX_MAX_TEAMS = 25;
    public static final int DEFAULT_MAX_TEAMS = 25;
    /** [BR-MATCHTEAM] maxTeamSize 合法区间与默认值（1~4，四排）。 */
    public static final int MIN_MAX_TEAM_SIZE = 1;
    public static final int MAX_MAX_TEAM_SIZE = 4;
    public static final int DEFAULT_MAX_TEAM_SIZE = 4;
    /** [BR-WARMUP-CFG] warmupSeconds 合法区间与默认值（10 秒 ~ 30 分钟，默认 5 分钟）。 */
    public static final int MIN_WARMUP_SECONDS = 10;
    public static final int MAX_WARMUP_SECONDS = 1800;
    public static final int DEFAULT_WARMUP_SECONDS = 300;
    /** [BR-WARMUP-CFG] requiredPlayersToStart 默认值（下限恒为 1，上限 = getMaxPlayers()）。 */
    public static final int DEFAULT_REQUIRED_PLAYERS_TO_START = 16;
    /** [BR-REDZONE 模块一] redZoneRadius 合法区间与默认值（20 ~ 150 格，默认 50）。 */
    public static final int MIN_RED_ZONE_RADIUS = 20;
    public static final int MAX_RED_ZONE_RADIUS = 150;
    public static final int DEFAULT_RED_ZONE_RADIUS = 50;
    /** [BR-REDZONE 模块一] redZoneIntervalSeconds 合法区间与默认值（30 ~ 600 秒，默认 120）。 */
    public static final int MIN_RED_ZONE_INTERVAL_SECONDS = 30;
    public static final int MAX_RED_ZONE_INTERVAL_SECONDS = 600;
    public static final int DEFAULT_RED_ZONE_INTERVAL_SECONDS = 120;
    /** [BR-BOT-WAVE] botWaveIntervalSeconds 合法区间与默认值（10 ~ 600 秒，默认 30）。 */
    public static final int MIN_BOT_WAVE_SECONDS = 10;
    public static final int MAX_BOT_WAVE_SECONDS = 600;
    public static final int DEFAULT_BOT_WAVE_SECONDS = 30;

    /** 物资刷新与空投的合法配置区间。 */
    public static final int MIN_MAX_LOOT_BOXES = 1;
    public static final int MAX_MAX_LOOT_BOXES = 10000;
    public static final int DEFAULT_MAX_LOOT_BOXES = 300;
    public static final int MIN_MAX_AIRDROPS = 0;
    public static final int MAX_MAX_AIRDROPS = 20;
    public static final int DEFAULT_MAX_AIRDROPS = 2;

    /**
     * 治理所有物资配置：字符串只做必要清洗（空值归一为可安全解析的空字符串），
     * 数字配置夹回合法区间。旧 JSON 缺字段时 Gson 保留初始值。
     */
    public void normalizeLootConfiguration() {
        lootPool = com.paimeng.battleroyale.game.LootPoolParser.cleanConfiguration(lootPool);
        airdropLootPool = com.paimeng.battleroyale.game.LootPoolParser.cleanConfiguration(airdropLootPool);
        maxLootBoxes = Math.max(MIN_MAX_LOOT_BOXES,
                Math.min(MAX_MAX_LOOT_BOXES, maxLootBoxes));
        maxAirdrops = Math.max(MIN_MAX_AIRDROPS,
                Math.min(MAX_MAX_AIRDROPS, maxAirdrops));
        List<Integer> stages = new ArrayList<>();
        if (airdropStages != null) {
            for (Integer stage : airdropStages) {
                if (stage != null && stage >= 1 && stage <= ZonePhaseConfig.MAX_PHASES) {
                    stages.add(stage);
                }
            }
        }
        airdropStages = stages.isEmpty() ? new ArrayList<>(List.of(2, 4)) : stages;
    }

    /**
     * [BR-MATCHTEAM] 把 maxTeams / maxTeamSize 治理成合法值：
     * 旧地图 JSON 缺字段（Gson 保留初始值）/ 手改越界 / 0 负数一律夹回区间。
     * 读盘 / 落盘 / 收编辑包时都调用。
     *
     * <p>[BR-WARMUP-CFG] 同一道闸顺带治理热身配置：
     * {@link #warmupSeconds} 夹回 10 ~ 1800 秒（坏值回默认 300）；
     * {@link #requiredPlayersToStart} 保证 ≥ 1 且<b>不大于总人数上限</b>——
     * 先治理完 maxTeams / maxTeamSize 再钳制，保证比较基准是合法容量。
     */
    public int maxBotFill = 0;

    /**
     * [BR-BOT-WAVE] 重试池人机补刷的触发间隔（秒）：每波之间再随机加最多一半的浮动，
     * 防止卡整点。旧 JSON 缺字段时 Gson 保留初始值；读盘 / 落盘 / 收包过治理闸。
     */
    public int botWaveIntervalSeconds = DEFAULT_BOT_WAVE_SECONDS;

    public static final int DEFAULT_TDM_KILL_TARGET = 30;
    public static final int MAX_TDM_KILL_TARGET = 1000;
    public static final int DEFAULT_TDM_RESPAWN_DELAY = 3;
    public static final int MAX_TDM_RESPAWN_DELAY = 60;
    public static final int MAX_TDM_POOL_LENGTH = 4096;
    public String modeId = "classic";
    /** 模式包允许覆盖的参数；房间副本里是合并默认值后的结果。 */
    public com.google.gson.JsonObject modeParams = new com.google.gson.JsonObject();
    public static final int DEFAULT_TDM_TEAM_SIZE = 4;
    public static final int MAX_TDM_TEAM_SIZE = 16;
    public int tdmTeamSize = DEFAULT_TDM_TEAM_SIZE;
    public int tdmBotFill = 0;
    public int tdmRequiredPlayers = 2;
    /** 客户端从服务端列表取得的状态，点位坐标仍仅由工具保存。 */
    public transient int syncedRedSpawns, syncedBlueSpawns, syncedShops;
    public int tdmKillTarget = DEFAULT_TDM_KILL_TARGET;
    public int tdmRespawnDelay = DEFAULT_TDM_RESPAWN_DELAY;
    /** 留空使用默认装备池；供团队竞技终端使用。 */
    @com.google.gson.annotations.SerializedName(value = "tdmTerminalPool", alternate = "tdmWeaponPool")
    public String tdmTerminalPool = "";

    public static final int MAX_ASSAULT_LOADOUT = 8192;
    public String assaultAttackerLoadout = "";
    public String assaultDefenderLoadout = "";
    public boolean defenderRespawn = false;
    public boolean assaultAttackersNpcOnly = false;
    public boolean assaultPlaySelfDeathSound = false;
    public boolean assaultPlayDisconnectDeathSound = false;
    /** 留空代表缺少自定义音效时静默；非空须为原版 SoundEvent ID。 */
    public String assaultEliminationFallbackSound = "minecraft:entity.player.death";
    public int assaultRespawnDelay = DEFAULT_TDM_RESPAWN_DELAY;
    public ObjectiveArea assaultObjective;
    public static final int MAX_ASSAULT_ROUTES = 16;
    public static final int MAX_ASSAULT_ROUTE_POINTS = 64;
    /** 仅攻防比赛读取；路线和点的顺序均保留，不经过客户端编辑包。 */
    public List<AssaultRoute> assaultRoutes = new ArrayList<>();
    /** 编辑副本中正在绘制的编号；关闭当前路线或保存地图后重新开始。 */
    public transient int drawingAssaultRouteId;
    /** 不用未修改的旧草稿覆盖后来保存的路线。 */
    public transient boolean assaultRoutesEdited;

    public record RoutePoint(int x, int y, int z) {
        public net.minecraft.core.BlockPos pos() { return new net.minecraft.core.BlockPos(x, y, z); }
    }

    public record AssaultRoute(int id, List<RoutePoint> points) {
        public AssaultRoute {
            points = points == null ? List.of() : points.stream()
                    .filter(java.util.Objects::nonNull).limit(MAX_ASSAULT_ROUTE_POINTS).toList();
        }
    }

    public void copyAssaultRoutes(GameMap source) {
        List<AssaultRoute> result = new ArrayList<>();
        if (source.assaultRoutes != null) {
            var ids = new java.util.HashSet<Integer>();
            for (AssaultRoute route : source.assaultRoutes) {
                if (route != null && route.id() > 0 && !route.points().isEmpty() && ids.add(route.id())) {
                    result.add(route); // 路线和点都是不可变值，房间只需复制外层列表。
                    if (result.size() == MAX_ASSAULT_ROUTES) break;
                }
            }
        }
        assaultRoutes = result;
    }
    /** 仅用于团队竞技和攻防；由服务端地图 JSON 配置。 */
    public boolean botCanBreakBlocks = false;
    public boolean botCanPlaceBlocks = true;

    /** 两角都包含在据点内；运行时统一转换成半开区间。 */
    public record ObjectiveArea(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public net.minecraft.world.phys.AABB bounds() {
            return new net.minecraft.world.phys.AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0);
        }
        public boolean valid() { return minX <= maxX && minY <= maxY && minZ <= maxZ; }
        public boolean contains(net.minecraft.core.BlockPos pos) {
            return pos.getX() >= minX && pos.getX() <= maxX && pos.getY() >= minY && pos.getY() <= maxY
                    && pos.getZ() >= minZ && pos.getZ() <= maxZ;
        }
    }

    public static final int MAX_TEAM_SPAWNS = 16;
    public List<TeamSpawnPoint> redSpawnPoints = new ArrayList<>();
    public List<TeamSpawnPoint> blueSpawnPoints = new ArrayList<>();

    public static final int MAX_SHOP_POINTS = 64;
    /** 商店坐标仅由服务端工具和地图 JSON 管理，不随编辑器封包传输。 */
    public List<ShopPoint> shopPoints = new ArrayList<>();

    public record ShopPoint(int x, int y, int z) {
        public net.minecraft.core.BlockPos pos() { return new net.minecraft.core.BlockPos(x, y, z); }
    }

    public void copyShopPoints(GameMap source) {
        shopPoints = source.shopPoints == null ? new ArrayList<>() : new ArrayList<>(source.shopPoints.stream()
                .filter(java.util.Objects::nonNull).distinct().limit(MAX_SHOP_POINTS).toList());
    }

    public record TeamSpawnPoint(int x, int y, int z) {
        public net.minecraft.core.BlockPos pos() { return new net.minecraft.core.BlockPos(x, y, z); }
    }

    public void copyTeamSpawns(GameMap source) {
        redSpawnPoints = teamSpawns(source.redSpawnPoints);
        blueSpawnPoints = teamSpawns(source.blueSpawnPoints);
    }

    private static List<TeamSpawnPoint> teamSpawns(List<TeamSpawnPoint> input) {
        return input == null ? new ArrayList<>() : new ArrayList<>(input.stream()
                .filter(java.util.Objects::nonNull).distinct().limit(MAX_TEAM_SPAWNS).toList());
    }
    /** 旧地图兼容字段；读入时仅在 modeId 缺失时用于决定玩法。 */
    public boolean enableFrozenMode = false;

    public String effectiveModeId() {
        return modeId == null || modeId.isBlank() ? (enableFrozenMode ? "frozen" : "classic") : modeId.trim();
    }

    public boolean isFrozenMode() { return "frozen".equals(effectiveModeId()); }

    public void copyMode(GameMap source) {
        modeParams = source.modeParams == null ? new com.google.gson.JsonObject() : source.modeParams.deepCopy();
        modeId = source.effectiveModeId();
        enableFrozenMode = isFrozenMode();
        tdmTeamSize = source.getTdmTeamSize();
        tdmBotFill = source.getTdmBotFill();
        tdmRequiredPlayers = Math.max(1, Math.min(2 * tdmTeamSize, source.tdmRequiredPlayers));
        syncedRedSpawns = source.syncedRedSpawns;
        syncedBlueSpawns = source.syncedBlueSpawns;
        syncedShops = source.syncedShops;
        tdmKillTarget = source.tdmKillTarget <= 0 ? DEFAULT_TDM_KILL_TARGET
                : Math.min(MAX_TDM_KILL_TARGET, source.tdmKillTarget);
        tdmRespawnDelay = source.tdmRespawnDelay <= 0 ? DEFAULT_TDM_RESPAWN_DELAY
                : Math.min(MAX_TDM_RESPAWN_DELAY, source.tdmRespawnDelay);
        String pool = com.paimeng.battleroyale.game.LootPoolParser.cleanConfiguration(source.tdmTerminalPool);
        tdmTerminalPool = pool.length() <= MAX_TDM_POOL_LENGTH ? pool : "";
        assaultAttackerLoadout = cleanAssaultLoadout(source.assaultAttackerLoadout, "攻方");
        assaultDefenderLoadout = cleanAssaultLoadout(source.assaultDefenderLoadout, "守方");
        defenderRespawn = source.defenderRespawn;
        assaultAttackersNpcOnly = source.assaultAttackersNpcOnly;
        assaultPlaySelfDeathSound = source.assaultPlaySelfDeathSound;
        assaultPlayDisconnectDeathSound = source.assaultPlayDisconnectDeathSound;
        String sound = source.assaultEliminationFallbackSound;
        assaultEliminationFallbackSound = sound == null || sound.length() > 128 ? "" : sound.trim();
        assaultRespawnDelay = Math.max(1, Math.min(MAX_TDM_RESPAWN_DELAY, source.assaultRespawnDelay));
        assaultObjective = source.assaultObjective;
        botCanBreakBlocks = source.botCanBreakBlocks;
        botCanPlaceBlocks = source.botCanPlaceBlocks;
    }
    public static boolean isAssaultLoadoutTooLong(String text) {
        return text != null && (text.length() > MAX_ASSAULT_LOADOUT
                || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_ASSAULT_LOADOUT);
    }

    private String cleanAssaultLoadout(String text, String role) {
        if (isAssaultLoadoutTooLong(text)) {
            com.paimeng.battleroyale.BattleRoyaleMod.LOGGER.warn(
                    "[BR-ASSAULT] 地图 {} {}配装超过 {} 字节，已拒绝加载该栏，请缩短原配置", mapId, role, MAX_ASSAULT_LOADOUT);
            return "";
        }
        return com.paimeng.battleroyale.game.LootPoolParser.cleanConfiguration(text);
    }

    public int blizzardCount = 2;
    public int blizzardDurationSeconds = 180;
    /** 极寒模式下每次晴天（两场暴风雪之间）的持续秒数，默认 180；旧 JSON 缺字段时 Gson 保留初始值。 */
    public int clearWeatherDurationSeconds = 180;

    public void copyWeather(GameMap source) {
        blizzardCount = Math.max(1, Math.min(10, source.blizzardCount));
        blizzardDurationSeconds = Math.max(30, Math.min(600, source.blizzardDurationSeconds));
        clearWeatherDurationSeconds = Math.max(30, Math.min(600, source.clearWeatherDurationSeconds));
    }

    public void normalizeMatchLimits() {
        copyWeather(this);
        maxBotFill = Math.max(0, Math.min(100, maxBotFill));
        // [BR-BOT-WAVE] 坏值（0 / 负）回默认 30 秒，越界夹回 10 ~ 600 秒。
        if (botWaveIntervalSeconds <= 0) {
            botWaveIntervalSeconds = DEFAULT_BOT_WAVE_SECONDS;
        }
        botWaveIntervalSeconds = Math.min(MAX_BOT_WAVE_SECONDS,
                Math.max(MIN_BOT_WAVE_SECONDS, botWaveIntervalSeconds));
        maxRooms = Math.min(8, Math.max(1, maxRooms));
        if (maxTeams < MIN_MAX_TEAMS || maxTeams > MAX_MAX_TEAMS) {
            maxTeams = maxTeams <= 0 ? DEFAULT_MAX_TEAMS
                    : Math.min(MAX_MAX_TEAMS, Math.max(MIN_MAX_TEAMS, maxTeams));
        }
        if (maxTeamSize < MIN_MAX_TEAM_SIZE || maxTeamSize > MAX_MAX_TEAM_SIZE) {
            maxTeamSize = maxTeamSize <= 0 ? DEFAULT_MAX_TEAM_SIZE
                    : Math.min(MAX_MAX_TEAM_SIZE, Math.max(MIN_MAX_TEAM_SIZE, maxTeamSize));
        }
        // [BR-WARMUP-CFG] 热身倒计时：0 / 负数 / 离谱小值回默认，越界夹回 10 ~ 1800 秒。
        if (warmupSeconds <= 0) {
            warmupSeconds = DEFAULT_WARMUP_SECONDS;
        }
        warmupSeconds = Math.min(MAX_WARMUP_SECONDS,
                Math.max(MIN_WARMUP_SECONDS, warmupSeconds));
        // [BR-WARMUP-CFG] 开局人数门槛：下限 1；上限 = 本图动态人数上限（填超自动钳回）。
        requiredPlayersToStart = Math.min(maxTeams * maxTeamSize,
                Math.max(1, requiredPlayersToStart));
        // [BR-REDZONE 模块一] 轰炸区半径与触发间隔：坏值（0 / 负 / 离谱）回默认，越界夹回区间。
        normalizeRedZone();
    }

    /**
     * [BR-REDZONE 模块一] 把 {@link #redZoneRadius} / {@link #redZoneIntervalSeconds}
     * 治理成合法值：半径夹回 20 ~ 150 格（≤ 0 回默认 50），
     * 间隔夹回 30 ~ 600 秒（≤ 0 回默认 120）。读盘 / 落盘 / 收编辑包都过这里。
     */
    public void normalizeRedZone() {
        if (redZoneRadius <= 0) {
            redZoneRadius = DEFAULT_RED_ZONE_RADIUS;
        }
        redZoneRadius = Math.min(MAX_RED_ZONE_RADIUS,
                Math.max(MIN_RED_ZONE_RADIUS, redZoneRadius));
        if (redZoneIntervalSeconds <= 0) {
            redZoneIntervalSeconds = DEFAULT_RED_ZONE_INTERVAL_SECONDS;
        }
        redZoneIntervalSeconds = Math.min(MAX_RED_ZONE_INTERVAL_SECONDS,
                Math.max(MIN_RED_ZONE_INTERVAL_SECONDS, redZoneIntervalSeconds));
    }

    /**
     * [r149 DYNCAP 模块一] 地图动态人数上限 = maxTeamSize * maxTeams
     * （例：单队 4 人 × 最多 25 队 = 100 人；改 4×8 就是 32 人）。
     *
     * <p>旧版这里是一个写死的 {@code maxPlayers = 100} 字段，与队伍配置完全脱钩，
     * 队长带满员队进图时会出现「上限 100 人但根本组不出 100 人」的误导。
     * 该字段连同它在 JSON / 网络包里的往返已整体移除：人数上限是**派生值**，
     * 唯一事实来源是 maxTeams / maxTeamSize 两个配置（读盘 / 收包都先过
     * {@link #normalizeMatchLimits()}，所以乘积必然落在 2~100 的合法区间，
     * Math.max(1, ...) 只是对未经治理的临时对象兜底）。
     */
    public boolean isTeamDeathmatch() {
        var pack = com.paimeng.battleroyale.game.mode.ModepackManager.get(effectiveModeId());
        return "tdm".equals(effectiveModeId()) || (pack != null && "tdm".equals(pack.handler().modeId()));
    }

    public boolean isAssault() {
        var pack = com.paimeng.battleroyale.game.mode.ModepackManager.get(effectiveModeId());
        return "assault".equals(effectiveModeId()) || (pack != null && "assault".equals(pack.handler().modeId()));
    }

    public boolean usesRedBlueTeams() { return isTeamDeathmatch() || isAssault(); }

    public int startPlayerMinimum() {
        if (isAssault()) return Math.max(assaultAttackersNpcOnly || getAssaultBotFill() > 0 ? 1 : 2,
                Math.min(tdmRequiredPlayers, getMaxPlayers()));
        return isTeamDeathmatch() ? Math.max(1, Math.min(tdmRequiredPlayers, getMaxPlayers())) : requiredPlayersToStart;
    }

    public int getTdmTeamSize() {
        return tdmTeamSize <= 0 ? DEFAULT_TDM_TEAM_SIZE : Math.min(MAX_TDM_TEAM_SIZE, tdmTeamSize);
    }

    public int getTdmBotFill() {
        return Math.max(0, Math.min(2 * getTdmTeamSize() - 1, tdmBotFill));
    }

    public int getAssaultBotFill() { return getTdmBotFill(); }

    public int getMaxPlayers() {
        if (isAssault() && assaultAttackersNpcOnly) return getTdmTeamSize();
        return usesRedBlueTeams() ? 2 * getTdmTeamSize() : Math.max(1, maxTeams * maxTeamSize);
    }
}
