package com.paimeng.battleroyale.map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.awt.image.BufferedImage;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 地图 JSON 与导入存档的统一管理器。 */
public final class MapManager {
    public static final MapManager INSTANCE = new MapManager();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Map<String, GameMap> maps = new LinkedHashMap<>();
    private static void noteLostChunk(CopyState st, ChunkPos pos, String reason) {
        st.lost.incrementAndGet();
        BattleRoyaleMod.LOGGER.error("[BR-COPY-VERIFY] 房间 {} 目标写入失败 ChunkPos={}：{}",
                st.destinationRegion.getParent(), pos, reason);
    }

    private MapManager() {}

    public Path directory() {
        return FabricLoader.getInstance().getConfigDir().resolve("battleroyale").resolve("maps");
    }

    public Path importDirectory() {
        return FabricLoader.getInstance().getConfigDir().resolve("battleroyale").resolve("import");
    }

    public synchronized void loadAll() {
        maps.clear();
        try {
            Files.createDirectories(directory());
            try (var stream = Files.list(directory())) {
                stream.filter(path -> path.getFileName().toString().endsWith(".json")).forEach(this::loadFile);
            }
        } catch (IOException e) {
            BattleRoyaleMod.LOGGER.warn("读取地图目录失败: {}", e.toString());
        }
        scanImports();
    }

    private void loadFile(Path path) {
        try {
            var json = com.google.gson.JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
            GameMap map = GSON.fromJson(json, GameMap.class);
            if (map != null) {
                if (!json.getAsJsonObject().has("modeId")) map.modeId = null;
                map.copyMode(map);
                map.copyTeamSpawns(map);
                map.copyShopPoints(map);
                map.copyAssaultRoutes(map);
            }
            if (map != null && map.mapId != null && !map.mapId.isBlank()) {
                // [BR-FLIGHT-SPEED] 旧地图 JSON 没有 flightSpeed 字段：Gson 保留初始值 4.0；
                // 坏值（手改出 0 / 负数 / 离谱大值）当场夹回安全区间。
                map.normalizeFlightSpeed();
                // [BR-MATCHTEAM] 同理：旧 JSON 没有 maxTeams / maxTeamSize，初始值 25 / 4；坏值夹回。
                map.normalizeMatchLimits();
                // [BR-LOOT] 旧 JSON 没有物资池配置：初始值（空串 / 默认上限）照常过治理闸。
                map.normalizeLootConfiguration();
                maps.put(map.mapId, map);
            }
        } catch (Exception e) {
            BattleRoyaleMod.LOGGER.warn("读取地图 {} 失败: {}", path, e.toString());
        }
    }

    public synchronized void saveAll() {
        for (GameMap map : maps.values()) {
            saveMap(map);
        }
    }

    public synchronized void saveMap(GameMap map) {
        if (map == null || map.mapId == null || !map.mapId.matches("[A-Za-z0-9_-]+")) {
            return;
        }
        try {
            Files.createDirectories(directory());
            map.normalizeFlightSpeed(); // [BR-FLIGHT-SPEED] 落盘前最后一道闸：JSON 里永远是合法速度
            map.normalizeMatchLimits();  // [BR-MATCHTEAM] 队伍上限同样过闸
            map.normalizeLootConfiguration(); // [BR-LOOT] 物资池 / 空投配置落盘前过闸
            map.copyMode(map);
            map.copyShopPoints(map);
            map.copyAssaultRoutes(map);
            ensureCover(map);
            Files.writeString(directory().resolve(map.mapId + ".json"), GSON.toJson(map), StandardCharsets.UTF_8);
            maps.put(map.mapId, map);
        } catch (IOException e) {
            BattleRoyaleMod.LOGGER.warn("保存地图 {} 失败: {}", map.mapId, e.toString());
        }
    }

    private void ensureCover(GameMap map) throws IOException {
        Path covers = directory().resolve("covers");
        Files.createDirectories(covers);
        Path target = covers.resolve(map.mapId + ".png");
        if (!Files.exists(target)) {
            Path source = null;
            if (map.sourceArchivePath != null && !map.sourceArchivePath.isBlank()) {
                Path root = Path.of(map.sourceArchivePath);
                for (String name : new String[] {"icon.png", "cover.png", "thumbnail.png"}) {
                    Path candidate = root.resolve(name);
                    if (Files.isRegularFile(candidate)) {
                        source = candidate;
                        break;
                    }
                }
            }
            if (source != null) {
                Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                BufferedImage placeholder = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
                int color = 0xFF466B4A;
                for (int y = 0; y < 32; y++) {
                    for (int x = 0; x < 32; x++) {
                        placeholder.setRGB(x, y, color);
                    }
                }
                ImageIO.write(placeholder, "png", target.toFile());
            }
        }
        map.coverImagePath = "covers/" + map.mapId + ".png";
    }

    public synchronized GameMap getMap(String id) {
        return maps.get(id);
    }

    /**
     * 按地图配置记录的源存档路径查找地图，不使用副本维度 ID 作为 key。
     *
     * <p>比较做归一化：统一反斜杠 / 正斜杠方向、去掉结尾多余分隔符、忽略大小写
     * （Windows 下同一个目录可能被写成大小写不同、斜杠不同的路径）。
     * 完整路径都对不上时，再退一步按「存档目录名」匹配（存档都放在 import 目录下）。
     */
    public synchronized GameMap findBySourceArchivePath(String sourceArchivePath) {
        if (sourceArchivePath == null || sourceArchivePath.isBlank()) {
            return null;
        }
        try {
            String wanted = normalizePathKey(sourceArchivePath);
            String wantedName = lastSegment(wanted);
            GameMap byName = null;
            List<String> candidates = new ArrayList<>();
            for (GameMap map : maps.values()) {
                if (map.sourceArchivePath == null || map.sourceArchivePath.isBlank()) {
                    candidates.add(map.mapId + " -> (空)");
                    continue;
                }
                String key = normalizePathKey(map.sourceArchivePath);
                if (key.equals(wanted)) {
                    return map;
                }
                candidates.add(map.mapId + " -> " + map.sourceArchivePath);
                if (byName == null && !wantedName.isEmpty() && wantedName.equals(lastSegment(key))) {
                    byName = map;
                }
            }
            if (byName != null) {
                BattleRoyaleMod.LOGGER.info("源存档完整路径不一致，但按存档目录名匹配到地图 {}（请求={}）",
                        byName.mapId, sourceArchivePath);
                return byName;
            }
            BattleRoyaleMod.LOGGER.warn("未找到源存档对应的地图配置：路径={}，现有地图的 sourceArchivePath={}",
                    sourceArchivePath, candidates);
        } catch (RuntimeException e) {
            BattleRoyaleMod.LOGGER.warn("匹配地图源存档路径失败：{}", sourceArchivePath);
        }
        return null;
    }

    /** 路径归一化：统一斜杠方向、去尾部斜杠、转小写；不触碰文件系统，非法字符也不会抛异常。 */
    static String normalizePathKey(String raw) {
        String s = raw.trim().replace('\\', '/');
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    private static String lastSegment(String normalizedPath) {
        int idx = normalizedPath.lastIndexOf('/');
        return idx < 0 ? normalizedPath : normalizedPath.substring(idx + 1);
    }

    public synchronized GameMap createMap(String id, String displayName) {
        GameMap map = new GameMap();
        map.mapId = id;
        map.displayName = displayName;
        maps.put(id, map);
        return map;
    }

    public synchronized GameMap createMap(String id, String displayName, int minX, int minZ, int maxX, int maxZ) {
        GameMap map = createMap(id, displayName);
        map.minX = Math.min(minX, maxX);
        map.maxX = Math.max(minX, maxX);
        map.minZ = Math.min(minZ, maxZ);
        map.maxZ = Math.max(minZ, maxZ);
        map.zoneCenterX = (map.minX + map.maxX) / 2.0;
        map.zoneCenterZ = (map.minZ + map.maxZ) / 2.0;
        return map;
    }

    public synchronized boolean deleteMap(String id) {
        GameMap removed = maps.remove(id);
        if (removed == null) {
            return false;
        }
        try {
            Files.deleteIfExists(directory().resolve(id + ".json"));
        } catch (IOException ignored) {
        }
        return true;
    }

    public synchronized Collection<GameMap> listMaps() {
        return new ArrayList<>(maps.values());
    }

    public synchronized GameMap firstOrCreate() {
        if (!maps.isEmpty()) {
            return maps.values().iterator().next();
        }
        GameMap map = createMap("default", "默认地图");
        saveMap(map);
        return map;
    }

    /** 扫描 import 目录；zip 会解压到 _extracted 后再校验。 */
    public synchronized List<ArchiveEntry> scanImports() {
        List<ArchiveEntry> result = new ArrayList<>();
        try {
            Files.createDirectories(importDirectory());
            Path extracted = importDirectory().resolve("_extracted");
            Files.createDirectories(extracted);
            try (var stream = Files.list(importDirectory())) {
                stream.sorted().forEach(path -> {
                    try {
                        Path candidate = path;
                        if (Files.isRegularFile(path) && path.getFileName().toString().toLowerCase().endsWith(".zip")) {
                            candidate = extracted.resolve(stripZip(path.getFileName().toString()));
                            unzipIfNeeded(path, candidate);
                        }
                        ArchiveEntry entry = validateArchive(candidate);
                        if (entry != null) {
                            result.add(entry);
                        }
                    } catch (IOException e) {
                        BattleRoyaleMod.LOGGER.warn("扫描导入存档 {} 失败: {}", path, e.toString());
                    }
                });
            }
        } catch (IOException e) {
            BattleRoyaleMod.LOGGER.warn("创建导入目录失败: {}", e.toString());
        }
        return result;
    }

    public ArchiveEntry findArchive(String archiveName) {
        if (archiveName == null || archiveName.isBlank()) {
            return null;
        }
        for (ArchiveEntry entry : scanImports()) {
            if (archiveName.equals(entry.name()) || archiveName.equals(safeId(entry.name()))) {
                return entry;
            }
        }
        return null;
    }

    /**
     * 按名字定位 import 目录下的存档文件夹，返回绝对路径；找不到或不是完整存档时返回 null。
     *
     * <p>这里不做全目录扫描（scanImports 会统计整个存档体积，大存档很慢），只做几次存在性检查。
     * zip 解压出来的存档放在 {@code import/_extracted/} 下，所以两处都找一遍。
     */
    public Path resolveImportPath(String archiveName) {
        if (archiveName == null || archiveName.isBlank()) {
            return null;
        }
        String cleaned = archiveName.trim().replace('\\', '/');
        if (cleaned.contains("/") || cleaned.equals(".") || cleaned.equals("..")) {
            return null;
        }
        Path root = importDirectory().toAbsolutePath().normalize();
        for (Path base : List.of(root, root.resolve("_extracted"))) {
            Path candidate = base.resolve(cleaned).normalize();
            if (!candidate.startsWith(root)) {
                continue;
            }
            if (Files.isDirectory(candidate) && Files.isRegularFile(candidate.resolve("level.dat"))) {
                return candidate;
            }
        }
        return null;
    }

    public static String safeId(String name) {
        String id = name == null ? "" : name.replaceAll("[^A-Za-z0-9_-]", "_");
        return id.isBlank() ? "imported_map" : id.substring(0, Math.min(48, id.length()));
    }

    private static String stripZip(String name) {
        return name.substring(0, name.length() - 4).replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static ArchiveEntry validateArchive(Path candidate) throws IOException {
        if (!Files.isDirectory(candidate)) {
            return null;
        }
        Path level = candidate.resolve("level.dat");
        Path region = candidate.resolve("region");
        if (!Files.isRegularFile(level) || !Files.isDirectory(region)) {
            return null;
        }
        long size;
        try (var stream = Files.walk(candidate)) {
            size = stream.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        }
        return new ArchiveEntry(candidate.getFileName().toString(), candidate.toAbsolutePath().normalize(), size, Files.getLastModifiedTime(level).toMillis());
    }

    private static void unzipIfNeeded(Path zip, Path target) throws IOException {
        if (Files.isRegularFile(target.resolve("level.dat")) && Files.isDirectory(target.resolve("region"))) {
            return;
        }
        Files.createDirectories(target);
        try (InputStream input = Files.newInputStream(zip); ZipInputStream zin = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                Path out = target.resolve(entry.getName()).normalize();
                if (!out.startsWith(target)) {
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zin, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        Path nested = findLevelRoot(target);
        if (nested != null && !nested.equals(target)) {
            Path temp = target.resolveSibling(target.getFileName() + "_root");
            Files.move(nested, temp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (var stream = Files.list(temp)) {
                stream.forEach(p -> {
                    try {
                        Files.move(p, target.resolve(p.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ignored) {
                    }
                });
            }
            Files.deleteIfExists(temp);
        }
    }

    private static Path findLevelRoot(Path root) throws IOException {
        try (var stream = Files.walk(root, 3)) {
            return stream.filter(p -> p.getFileName().toString().equals("level.dat")).map(Path::getParent).findFirst().orElse(root);
        }
    }

    /**
     * 区块复制结果：error 非空 = 前置检查失败，调用方必须中止创建游戏维度；
     * skipped = true 表示目标维度已有数据、按「不覆盖已有数据」原则跳过了复制（不是错误）；
     * fatal = true 表示写盘侧致命故障（磁盘满 / 目录不可写），调用方要按「检查磁盘空间」提示玩家。
     */
    public static final class CopyOutcome {
        public final int copied;
        public final int placeholders;
        public final String error;
        public final boolean skipped;
        public final boolean fatal;

        private CopyOutcome(int copied, String error, boolean skipped, boolean fatal) {
            this(copied, error, skipped, fatal, 0);
        }

        private CopyOutcome(int copied, String error, boolean skipped, boolean fatal, int placeholders) {
            this.copied = copied;
            this.placeholders = placeholders;
            this.error = error;
            this.skipped = skipped;
            this.fatal = fatal;
        }

        static CopyOutcome ok(int copied, int placeholders) {
            return new CopyOutcome(copied, null, false, false, placeholders);
        }

        static CopyOutcome skip() {
            return new CopyOutcome(0, null, true, false);
        }

        static CopyOutcome fail(String message) {
            return new CopyOutcome(0, message, false, false);
        }

        static CopyOutcome fail(String message, int copiedSoFar) {
            return new CopyOutcome(copiedSoFar, message, false, false);
        }

        /** [BR-COPY-SAFE] 写盘致命故障：复制被中止，目标维度数据不完整（不会有完成标记）。 */
        static CopyOutcome failFatal(String message, int copiedSoFar) {
            return new CopyOutcome(copiedSoFar, message, false, true);
        }
    }

    /**
     * [BR-COPY-PROGRESS] 复制进度回调：每处理完一个 region 分片（无论成功、坏块跳过还是分片缺失）
     * 都会回调一次 onRegionFileDone(done, total)。回调发生在复制工作线程上，
     * 实现方（GameWorldManager）负责转回服务端主线程刷新 BossBar。
     */
    public interface CopyProgressListener {
        void onRegionFileDone(int done, int total);
    }

    /**
     * [BR-COPY-SAFE] 复制完成标记文件名：放在目标 region 目录里。
     * 只有整个复制【全部成功】后才写这个文件；dataAlreadyOnDisk 与防覆盖守卫都必须
     * 见到它才认定「数据已复制完整」。上次复制到一半被打断（崩溃 / 磁盘满 / 关服）留下的
     * 半成品目录没有这个标记 → 会被判定为残缺，清掉重拷，从根上解决
     * 「大地图偶发丢区块：复制中断过一次，之后就永远缺一片」。
     */
    private static final String COPY_MARKER = ".br_copy_complete";

    /** [BR-COPY-SAFE] 并行复制最多同时用几个线程（每个 region 分片一个文件，单文件只归一个线程独占读写）。 */
    private static final int COPY_PARALLELISM = 4;

    /**
     * [BR-LAG] 复制并行度上限（可运行时下调）。
     *
     * <p>专用服务器上磁盘只服务游戏，4 线程没问题；但"单人存档开放到局域网"时，
     * 房主自己的客户端也在这台机器上跑，4 个线程同时狂读狂写会把磁盘占满，
     * 房主整机一卡，另一台机器的客户端就可能等到 TCP 超时。
     * 所以局域网/单人环境下 {@link com.paimeng.battleroyale.map.GameWorldManager}
     * 会在开拷前把它降到 2，牺牲一点复制时间换房主的响应性。
     */
    private static volatile int parallelismLimit = COPY_PARALLELISM;

    /** [BR-LAG] 正在进行的复制任务数（供卡顿探针读取，跨维度也计数）。 */
    private static final AtomicInteger ACTIVE_COPY_TASKS = new AtomicInteger();

    /** [BR-LAG] 设置复制并行度上限（1 ~ {@value #COPY_PARALLELISM}）。 */
    public static void setParallelismLimit(int limit) {
        parallelismLimit = Math.max(1, Math.min(COPY_PARALLELISM, limit));
    }

    /** [BR-LAG] 当前是否有区块复制任务在跑。 */
    public static boolean isCopying() {
        return ACTIVE_COPY_TASKS.get() > 0;
    }

    /** [BR-COPY-SAFE] 等待全部并行分片收尾的上限：30 分钟（超大地图磁盘慢也够用；超时按失败中止，不会挂死后台线程）。 */
    private static final long COPY_AWAIT_TIMEOUT_MS = 30L * 60L * 1000L;

    /** [BR-LAG] 每复制多少个区块主动让出一次 IO：把"连续狂读狂写"打成小段，房主和客户端的读写能插进来。 */
    private static final int COPY_IO_YIELD_CHUNKS = 16;

    /** [BR-LAG] 每次让出多少毫秒（1 ms 对总耗时几乎无影响，但磁盘队列有明显空档）。 */
    private static final long COPY_IO_YIELD_MS = 1L;

    /** 先扫描选区，再按区块复制；源存档不改动，选区外不落盘。 */
    public CopyOutcome copySelectedChunks(GameMap map, Path destinationRegion) {
        return copySelectedChunks(map, destinationRegion, null);
    }

    /**
     * [BR-LAG] 复制入口包一层计数：卡顿探针据此在日志里标出"当时正在复制区块"。
     * 真正的复制逻辑在 {@link #copySelectedChunksInternal}。
     */
    public CopyOutcome copySelectedChunks(GameMap map, Path destinationRegion, CopyProgressListener progress) {
        ACTIVE_COPY_TASKS.incrementAndGet();
        try {
            return copySelectedChunksInternal(map, destinationRegion, progress);
        } finally {
            ACTIVE_COPY_TASKS.decrementAndGet();
        }
    }

    private CopyOutcome copySelectedChunksInternal(GameMap map, Path destinationRegion,
                                                    CopyProgressListener progress) {
        String mapId = map == null ? "?" : map.mapId;
        if (map == null) {
            String error = "游戏维度生成失败：地图配置为 null";
            BattleRoyaleMod.LOGGER.error(error);
            return CopyOutcome.fail(error);
        }
        if (map.sourceArchivePath == null || map.sourceArchivePath.isBlank()) {
            String error = "游戏维度生成失败：map.sourceArchivePath 为空（config/battleroyale/maps/"
                    + mapId + ".json 没有记录源存档路径）。请在游戏内执行 /paimengmods manager gui 打开地图管理，"
                    + "在「地图管理」里点开这张地图的详情，点「点击关联存档」选中 import 目录下的存档（会自动保存），"
                    + "再进入游戏维度或执行 /paimengmods manager game rebuild " + mapId + "。";
            BattleRoyaleMod.LOGGER.error(error);
            return CopyOutcome.fail(error);
        }
        Path sourceRoot = Path.of(map.sourceArchivePath);
        Path sourceRegion = sourceRoot.resolve("region");
        boolean regionExists = Files.isDirectory(sourceRegion);
        BattleRoyaleMod.LOGGER.info("源 region 目录：{}，存在：{}", sourceRegion, regionExists);
        if (!regionExists) {
            String error = "游戏维度生成失败：源存档缺少 region 目录：" + sourceRegion
                    + "（存档目录" + (Files.isDirectory(sourceRoot) ? "存在但不是一个完整存档" : "本身不存在")
                    + "）。请确认存档已解压导入到 config/battleroyale/import/ 下。";
            BattleRoyaleMod.LOGGER.error(error);
            return CopyOutcome.fail(error);
        }
        // 选区方块坐标 → 区块索引：floorDiv 向负无穷取整，负坐标不会偏移一个区块。
        int minChunkX = Math.floorDiv(map.minX, 16);
        int maxChunkX = Math.floorDiv(map.maxX, 16);
        int minChunkZ = Math.floorDiv(map.minZ, 16);
        int maxChunkZ = Math.floorDiv(map.maxZ, 16);
        long selectionChunks = ((long) maxChunkX - minChunkX + 1) * ((long) maxChunkZ - minChunkZ + 1);
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 复制粒度=逐区块 NBT 读写（方案 B）| mapId={} | "
                        + "源 region 绝对路径：{} | 目标 region 绝对路径：{}",
                mapId, sourceRegion.toAbsolutePath(), destinationRegion.toAbsolutePath());
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 选区方块坐标 X {}~{}，Z {}~{}（来自已保存的 GameMap 字段）"
                        + " → 选区覆盖区块范围 X {}~{}，Z {}~{}，共 {} 个区块；对应 region 范围 X {}~{}，Z {}~{}",
                map.minX, map.maxX, map.minZ, map.maxZ,
                minChunkX, maxChunkX, minChunkZ, maxChunkZ, selectionChunks,
                Math.floorDiv(minChunkX, 32), Math.floorDiv(maxChunkX, 32),
                Math.floorDiv(minChunkZ, 32), Math.floorDiv(maxChunkZ, 32));
        if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
            String error = "游戏维度生成失败：选区坐标异常（maxX/minX 或 maxZ/minZ 顺序颠倒），"
                    + "请在编辑副本里重新圈选并保存地图。";
            BattleRoyaleMod.LOGGER.error("[BR-COPY-DIAG] {}", error);
            return CopyOutcome.fail(error);
        }
        // [BR-COPY-SAFE] 目标目录就绪 + 防覆盖守卫：带完成标记的已有数据才允许跳过复制；
        // 有 .mca 却没标记 = 上次复制被打断的半成品，清掉重拷（丢区块的主要根因）。
        try {
            Files.createDirectories(destinationRegion);
            boolean destHasData;
            try (var stream = Files.list(destinationRegion)) {
                destHasData = stream.filter(Files::isRegularFile)
                        .anyMatch(p -> p.getFileName().toString().endsWith(".mca")
                                || p.getFileName().toString().endsWith(".mcc"));
            }
            if (destHasData) {
                if (Files.isRegularFile(destinationRegion.resolve(COPY_MARKER))) {
                    BattleRoyaleMod.LOGGER.warn("[BR-COPY-DIAG] 目标游戏维度 {} 已存在带完成标记的 region 数据 → "
                                    + "跳过复制，不覆盖已有数据（要重新复制请先 manager game rebuild {}）",
                            destinationRegion.toAbsolutePath(), mapId);
                    return CopyOutcome.skip();
                }
                int purged = purgePartialCopy(destinationRegion);
                BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 目标游戏维度 {} 存在 {} 个上次复制中断的残留区块文件"
                                + "（.mca/.mcc）且没有完成标记 → 已清除，按选区重新完整复制",
                        destinationRegion.toAbsolutePath(), purged);
            }
        } catch (IOException e) {
            String error = "游戏维度生成失败：检查/创建目标 region 目录出错：" + e;
            BattleRoyaleMod.LOGGER.error(error);
            return CopyOutcome.fail(error);
        }
        // [BR-COPY-PROGRESS] 先枚举选区覆盖的全部 region 分片，作为进度条的固定总数。
        int minRegionX = Math.floorDiv(minChunkX, 32);
        int maxRegionX = Math.floorDiv(maxChunkX, 32);
        int minRegionZ = Math.floorDiv(minChunkZ, 32);
        int maxRegionZ = Math.floorDiv(maxChunkZ, 32);
        long tileCount = ((long) maxRegionX - minRegionX + 1) * ((long) maxRegionZ - minRegionZ + 1);
        if (tileCount > Integer.MAX_VALUE) return CopyOutcome.failFatal("地图覆盖的区域文件数量超过程序可处理范围", 0);
        List<int[]> tiles = new ArrayList<>((int) tileCount);
        int existingSources = 0;
        for (int rx = minRegionX; rx <= maxRegionX; rx++) {
            for (int rz = minRegionZ; rz <= maxRegionZ; rz++) {
                tiles.add(new int[]{rx, rz});
                if (Files.isRegularFile(sourceRegion.resolve("r." + rx + "." + rz + ".mca"))) {
                    existingSources++;
                }
            }
        }
        final int totalTiles = tiles.size();
        final int parallelism = Math.min(parallelismLimit, Math.max(1, totalTiles));
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 选区覆盖 region 分片共 {} 个（进度总数），其中源存档存在 {} 个；"
                        + "分片按 {} 线程并行独占复制（每个 .mca/.mcc 从开到关只归一个线程；"
                        + "[BR-LAG] 局域网/单机房主也在本机时并行度会降档，给房主留 IO）",
                totalTiles, existingSources, parallelism);
        CopyState st = new CopyState(sourceRegion, destinationRegion,
                minChunkX, maxChunkX, minChunkZ, maxChunkZ, map.spawnY);
        Path snapshots;
        try {
            snapshots = Files.createTempDirectory(destinationRegion, ".br_scan_");
        } catch (IOException ex) {
            return CopyOutcome.failFatal("无法在房间目录创建只读扫描用的副本：" + ex, 0);
        }
        try {
            runRegionPass(st, snapshots, tiles, parallelism, true, null);
            if (!st.writeAborted.get()) {
                BattleRoyaleMod.LOGGER.info("[BR-COPY-SCAN] 房间 {} 扫描完成：源缺失 {}，源损坏或不可读 {}，源目录 .mcc 总数 {}；开始写入",
                        destinationRegion.getParent(), st.missing.get(), st.bad.get(), countBySuffix(sourceRegion, ".mcc"));
                runRegionPass(st, snapshots, tiles, parallelism, false, progress);
            }
        } finally {
            try {
                purgePartialCopy(snapshots);
                Files.deleteIfExists(snapshots);
            } catch (IOException ex) {
                BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 无法清理房间扫描副本 {}：{}", snapshots, ex.toString());
            }
        }
        // [BR-COPY-SAFE] 写盘侧致命故障：中止建维度，让调用方给出「磁盘空间」红字提示。
        if (st.writeAborted.get()) {
            String error = st.fatalMessage.get() == null
                    ? "游戏维度生成失败：区块写盘发生致命故障（磁盘满 / 目录不可写 / 句柄耗尽）"
                    : st.fatalMessage.get();
            BattleRoyaleMod.LOGGER.error("[BR-COPY-SAFE] {}", error);
            return CopyOutcome.failFatal(error, st.copied.get());
        }
        long destMcc = countBySuffix(destinationRegion, ".mcc");
        long destMca = countBySuffix(destinationRegion, ".mca");
        List<String> writtenSorted = new ArrayList<>(st.writtenFiles);
        writtenSorted.sort(Comparator.naturalOrder());
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 复制完成：复制区块数 {}，选区覆盖区块数 {}"
                        + "（源缺失 {} 个、源损坏或不可读 {} 个、目标失败 {} 个）；实际写出目标 region 文件 {} 个：{}",
                st.copied.get(), selectionChunks, st.missing.get(), st.bad.get(), st.lost.get(),
                writtenSorted.size(), writtenSorted);
        if (st.lost.get() > 0 || st.copied.get() != selectionChunks) {
            return CopyOutcome.fail("有区块未通过目标写入验证；逐区块原因见 [BR-COPY-VERIFY]。", st.copied.get());
        }
        BattleRoyaleMod.LOGGER.info("[BR-COPY-SAFE] 房间 {} 含 {} 个修复占位区块",
                destinationRegion.getParent(), st.placeholders.get());
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 目标 region 目录核验：共 {} 个 .mca、{} 个 .mcc 外部超大区块流"
                        + "（.mcc 由原版 RegionFile 随区块自动写出，与 .mca 配套，不会复制或读取缺失导致区块变空气）",
                destMca, destMcc);
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 对比旧方案（整 region 文件复制）：选区与源存档的 {} 个 .mca 相交"
                        + "（合计约 {} MB，每个文件最多含 1024 个区块），旧粒度会把相交文件里选区外的区块一并复制；"
                        + "新粒度按区块复制，选区外区块保持虚空",
                st.intersectFiles.get(), st.intersectBytes.get() / (1024 * 1024));
        // [BR-COPY-SAFE] 全部成功：写完成标记。没有这个标记的目录会被下次复制判定为半成品并重拷。
        try {
            Files.writeString(destinationRegion.resolve(COPY_MARKER),
                    "copied=" + st.copied.get()
                            + "\nsrcMissing=" + st.missing.get()
                            + "\nsrcUnreadable=" + st.bad.get()
                            + "\nplaceholders=" + st.placeholders.get()
                            + "\nat=" + java.time.Instant.now() + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 数据本身已复制完整，只是标记没写上：本次照常成功，但下次重启可能被判定不完整重拷一次。
            BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 完成标记 {} 写入失败（本次数据已完整，"
                    + "但下次进入可能被视为残缺而重新复制一遍）：{}", COPY_MARKER, e.toString());
        }
        return CopyOutcome.ok(st.copied.get(), st.placeholders.get());
    }

    private static void runRegionPass(CopyState st, Path snapshots, List<int[]> tiles, int parallelism,
                                      boolean scan, CopyProgressListener progress) {
        AtomicInteger done = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(parallelism, r -> {
            Thread thread = new Thread(r, "battleroyale-region-copy");
            thread.setDaemon(true);
            return thread;
        });
        try {
            // 每个工作线程一次领取一个区域，避免给整张地图排队创建任务。
            AtomicInteger next = new AtomicInteger();
            for (int worker = 0; worker < parallelism; worker++) {
                pool.execute(() -> {
                    while (!st.writeAborted.get() && !Thread.currentThread().isInterrupted()) {
                        int index = next.getAndIncrement();
                        if (index >= tiles.size()) return;
                        int[] tile = tiles.get(index);
                        try {
                            processRegion(st, snapshots, tile[0], tile[1], scan);
                            if (progress != null) progress.onRegionFileDone(done.incrementAndGet(), tiles.size());
                        } catch (Throwable ex) {
                            String message = (scan ? "扫描" : "复制") + "区域 r." + tile[0] + "." + tile[1] + " 失败：" + ex;
                            st.fatal(message);
                            BattleRoyaleMod.LOGGER.error("[BR-COPY-SAFE] {} 房间 {}", message, st.destinationRegion.getParent());
                        }
                    }
                });
            }
        } finally {
            pool.shutdown();
        }
        boolean interrupted = false;
        try {
            if (pool.awaitTermination(COPY_AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return;
        } catch (InterruptedException ex) {
            interrupted = true;
        } finally {
            if (!pool.isTerminated()) {
                st.fatal("区块扫描或复制超时/被中断");
                pool.shutdownNow();
                // 先等文件句柄退出，再允许房间清理或重用同一个目录。
                while (!pool.isTerminated()) {
                    try {
                        pool.awaitTermination(1, TimeUnit.DAYS);
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** [BR-COPY-SAFE] 目标 region 目录里是否存在复制完成标记（GameWorldManager 持久化检查共用）。 */
    public static boolean hasCopyMarker(Path regionDir) {
        return regionDir != null && Files.isRegularFile(regionDir.resolve(COPY_MARKER));
    }

    /** [BR-COPY-SAFE] 清掉一次中断复制留下的半成品 .mca/.mcc，返回删除个数。 */
    private static int purgePartialCopy(Path destinationRegion) throws IOException {
        List<Path> stale = new ArrayList<>();
        try (var stream = Files.list(destinationRegion)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".mca") || n.endsWith(".mcc");
                    })
                    .forEach(stale::add);
        }
        int deleted = 0;
        for (Path p : stale) {
            if (Files.deleteIfExists(p)) deleted++;
        }
        return deleted;
    }

    /** 目录内以指定后缀结尾的普通文件数（收尾核验 .mca/.mcc 配对用）。 */
    private static long countBySuffix(Path directory, String suffix) {
        try (var stream = Files.list(directory)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(suffix))
                    .count();
        } catch (IOException e) {
            return -1;
        }
    }

    /**
     * [BR-COPY-SAFE] 单次复制的跨线程共享状态。计数全用原子类；
     * 文件层面每个线程只碰自己负责的 r.X.Z.mca（与它的 c.x.z.mcc），无共享句柄。
     */
    private static final class CopyState {
        final Path sourceRegion;
        final Path destinationRegion;
        final int minChunkX;
        final int maxChunkX;
        final int minChunkZ;
        final int maxChunkZ;
        final AtomicInteger copied = new AtomicInteger();
        /** 未生成/整片跳过的区块数：整片跳过一次可达 1024，选区大时总数超 int，用 long 计。 */
        final AtomicLong missing = new AtomicLong();
        final AtomicInteger bad = new AtomicInteger();
        final AtomicInteger placeholders = new AtomicInteger();
        final AtomicInteger lost = new AtomicInteger();
        final int floorY;
        final AtomicInteger intersectFiles = new AtomicInteger();
        final AtomicLong intersectBytes = new AtomicLong();
        final ConcurrentLinkedQueue<String> writtenFiles = new ConcurrentLinkedQueue<>();
        /** 写盘侧致命故障（磁盘满等）：置位后剩余分片直接跳过，本次复制判定失败且绝不写完成标记。 */
        final AtomicBoolean writeAborted = new AtomicBoolean();
        final AtomicReference<String> fatalMessage = new AtomicReference<>();

        CopyState(Path sourceRegion, Path destinationRegion,
                  int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, double spawnY) {
            this.floorY = Math.max(-64, Math.min(319, (int) Math.floor(spawnY) - 1));
            this.sourceRegion = sourceRegion;
            this.destinationRegion = destinationRegion;
            this.minChunkX = minChunkX;
            this.maxChunkX = maxChunkX;
            this.minChunkZ = minChunkZ;
            this.maxChunkZ = maxChunkZ;
        }

        void fatal(String message) {
            // 首个致命故障的原因最有信息量，后续的不覆盖。
            if (writeAborted.compareAndSet(false, true)) {
                fatalMessage.compareAndSet(null, message);
            }
        }
    }

    /**
     * [BR-COPY-SAFE] 复制一个 region 分片（选区与该分片的交集区块）。
     * 本方法只被分片归属的那一个工作线程调用：源与目标的 .mca（及自动伴生的 .mcc）
     * 全程被该线程独占，写完 flush + close 才收尾。
     */
    private static void processRegion(CopyState st, Path snapshots, int rx, int rz, boolean scan)
            throws IOException, InterruptedException {
        if (st.writeAborted.get()) return;
        String fileName = "r." + rx + "." + rz + ".mca";
        Path source = st.sourceRegion.resolve(fileName);
        Path snapshot = snapshots.resolve(fileName);
        List<ChunkPos> positions = new ArrayList<>();
        for (int cx = Math.max(st.minChunkX, rx * 32); cx <= Math.min(st.maxChunkX, rx * 32 + 31); cx++) {
            for (int cz = Math.max(st.minChunkZ, rz * 32); cz <= Math.min(st.maxChunkZ, rz * 32 + 31); cz++) {
                positions.add(new ChunkPos(cx, cz)); // RegionFile 自行用 & 31 计算局部索引。
            }
        }
        String sourceError = null;
        if (scan && !Files.notExists(source)) {
            // 原版 RegionFile.close 会补齐末尾扇区，只能在副本上打开。
            InputStream raw = null;
            try {
                raw = Files.newInputStream(source);
            } catch (IOException ex) {
                sourceError = "无法打开源区域文件：" + ex;
            }
            if (raw != null) {
                try (InputStream sourceBytes = raw) {
                    long bytes = Files.copy(sourceBytes, snapshot);
                    st.intersectFiles.incrementAndGet();
                    st.intersectBytes.addAndGet(bytes);
                }
            }
        }
        RegionFile reader = null;
        if (Files.isRegularFile(snapshot)) {
            try {
                // .mcc 的读取不会修改文件，可从源目录直接读取。
                reader = new RegionFile(snapshot, st.sourceRegion, false);
            } catch (IOException | RuntimeException ex) {
                sourceError = "原版无法打开源区域文件：" + ex;
            }
        }
        int writtenHere = 0;
        try (RegionFile input = reader;
             RegionFile writer = scan ? null : new RegionFile(st.destinationRegion.resolve(fileName), st.destinationRegion, false)) {
            for (int i = 0; i < positions.size(); i++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (i % COPY_IO_YIELD_CHUNKS == 0) Thread.sleep(COPY_IO_YIELD_MS);
                ChunkPos pos = positions.get(i);
                Path external = st.sourceRegion.resolve(externalName(pos));
                boolean hasExternal = Files.isRegularFile(external);
                CompoundTag nbt = null;
                String problem = sourceError;
                if (problem == null) {
                    try {
                        if (input != null) {
                            boolean indexed = input.hasChunk(pos);
                            try (DataInputStream in = input.getChunkDataInputStream(pos)) {
                                if (in != null) nbt = readChunk(in, pos);
                                else if (indexed) problem = "原版有索引但无法打开区块流（细节见原版日志）";
                            }
                        }
                        if (nbt == null && hasExternal && problem == null) problem = "没有可用索引，但存在同名外部流";
                    } catch (IOException | RuntimeException ex) {
                        problem = ex.toString();
                    }
                }
                if (scan) {
                    if (nbt == null) {
                        // 未生成区域可能连续缺失数万区块，只打印样例；扫描结束仍汇总完整数量。
                        if (problem == null) {
                            if (st.missing.incrementAndGet() > 16) continue;
                        } else st.bad.incrementAndGet();
                        BattleRoyaleMod.LOGGER.warn("[BR-COPY-SCAN] 房间 {} {} ChunkPos={}：{}；源 .mcc 存在={}",
                                st.destinationRegion.getParent(), problem == null ? "源缺失" : "源损坏或不可读", pos,
                                problem == null ? (input == null ? "无源区域文件" : "原版无有效索引；被原版丢弃的索引见其警告") : problem,
                                hasExternal);
                    } else if (hasExternal) {
                        BattleRoyaleMod.LOGGER.info("[BR-COPY-SCAN] 房间 {} ChunkPos={} 源 .mcc 存在=true",
                                st.destinationRegion.getParent(), pos);
                    }
                    continue;
                }
                if (nbt == null && hasExternal) {
                    Path staged = st.destinationRegion.resolve(externalName(pos));
                    try {
                        Files.copy(external, staged);
                        nbt = recoverExternal(staged, pos);
                        BattleRoyaleMod.LOGGER.info("[BR-COPY-SAFE] 房间 {} ChunkPos={} 从同名 .mcc 恢复成功",
                                st.destinationRegion.getParent(), pos);
                    } catch (IOException | RuntimeException ex) {
                        BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 房间 {} ChunkPos={} 外部流恢复失败：{}",
                                st.destinationRegion.getParent(), pos, ex.toString());
                    }
                    try {
                        // 只保留随后由原版写出的外部流，不能让重试用的临时流通过写后验证。
                        Files.deleteIfExists(staged);
                    } catch (IOException ex) {
                        noteLostChunk(st, pos, "无法删除重试用的外部流：" + ex);
                        continue;
                    }
                }
                boolean placeholder = nbt == null;
                try {
                    if (placeholder) nbt = placeholderChunk(pos, st.floorY);
                    try (DataOutputStream out = writer.getChunkDataOutputStream(pos)) {
                        NbtIo.write(nbt, out);
                        out.flush();
                    }
                    if (!writer.hasChunk(pos) || !writer.doesChunkExist(pos)) {
                        throw new IOException("目标 hasChunk / 区块流结构校验未通过");
                    }
                    if (placeholder && (st.placeholders.incrementAndGet() <= 16 || problem != null)) {
                        BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 房间 {} ChunkPos={} 已写入安全占位区块（{}）",
                                st.destinationRegion.getParent(), pos, problem == null ? "源缺失" : problem);
                    }
                    st.copied.incrementAndGet();
                    writtenHere++;
                } catch (IOException | RuntimeException ex) {
                    noteLostChunk(st, pos, ex.toString());
                }
            }
            if (writer != null) writer.flush();
        } catch (IOException | RuntimeException ex) {
            if (!scan) {
                for (ChunkPos pos : positions) noteLostChunk(st, pos, "所属区域文件无法打开或完整落盘：" + ex);
            }
            throw ex;
        }
        if (writtenHere > 0) st.writtenFiles.add(fileName + "（" + writtenHere + " 个区块）");
    }

    private static String externalName(ChunkPos pos) {
        return "c." + pos.x + "." + pos.z + ".mcc";
    }

    private static CompoundTag readChunk(DataInputStream in, ChunkPos pos) throws IOException {
        CompoundTag tag = NbtIo.read(in);
        CompoundTag data = tag.contains("Level", Tag.TAG_COMPOUND) ? tag.getCompound("Level") : tag;
        if (!data.contains("xPos", Tag.TAG_INT) || !data.contains("zPos", Tag.TAG_INT)
                || data.getInt("xPos") != pos.x || data.getInt("zPos") != pos.z) {
            throw new IOException("区块数据的坐标与索引不符：" + pos);
        }
        return tag;
    }

    private static CompoundTag recoverExternal(Path staged, ChunkPos pos) throws IOException {
        // 孤立 .mcc 没有压缩标记；只尝试 1.20.1 原版支持的格式，不读取或重建 MCA 文件头。
        IOException failure = new IOException("同名 .mcc 无法解码为该坐标的区块");
        for (RegionFileVersion version : List.of(RegionFileVersion.VERSION_DEFLATE,
                RegionFileVersion.VERSION_GZIP, RegionFileVersion.VERSION_NONE)) {
            try (InputStream raw = Files.newInputStream(staged);
                 DataInputStream in = new DataInputStream(version.wrap(raw))) {
                return readChunk(in, pos);
            } catch (IOException | RuntimeException ex) {
                failure.addSuppressed(ex);
            }
        }
        throw failure;
    }

    private static CompoundTag placeholderChunk(ChunkPos pos, int floorY) {
        CompoundTag nbt = new CompoundTag();
        nbt.putInt("DataVersion", SharedConstants.getCurrentVersion().getDataVersion().getVersion());
        nbt.putInt("xPos", pos.x);
        nbt.putInt("zPos", pos.z);
        nbt.putInt("yPos", -4); // 房间使用原版主世界高度，最低区段为 -4。
        nbt.putString("Status", "minecraft:full");
        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) Math.floorDiv(floorY, 16));
        CompoundTag states = new CompoundTag();
        ListTag palette = new ListTag();
        for (String id : List.of("minecraft:air", "minecraft:bedrock")) {
            CompoundTag state = new CompoundTag();
            state.putString("Name", id);
            palette.add(state);
        }
        states.put("palette", palette);
        long[] data = new long[256]; // 两种方块仍按原版最少 4 位存储；每层 16 个 long。
        int start = (floorY & 15) * 16;
        java.util.Arrays.fill(data, start, start + 16, 0x1111111111111111L);
        states.putLongArray("data", data);
        section.put("block_states", states);
        CompoundTag biomes = new CompoundTag();
        ListTag biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf("minecraft:plains"));
        biomes.put("palette", biomePalette);
        section.put("biomes", biomes);
        ListTag sections = new ListTag();
        sections.add(section);
        nbt.put("sections", sections);
        return nbt;
    }
}
