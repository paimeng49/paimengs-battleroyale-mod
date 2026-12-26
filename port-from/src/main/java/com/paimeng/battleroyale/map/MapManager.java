package com.paimeng.battleroyale.map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;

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
    /** [BR-COPY-SAFE] 单次复制最多打印多少条坏区块提示。 */
    private static final int BAD_CHUNK_LOG_LIMIT = 20;

    /** [BR-COPY-VERIFY] 同一 region 分片内连续多少个区块写失败才升级判定为磁盘级致命故障。 */
    private static final int WRITE_FATAL_STREAK = 3;

    /** [BR-COPY-VERIFY] 目标侧丢失区块坐标最多记多少个（写进收尾汇总，供管理员回源地图手动修补）。 */
    private static final int LOST_CHUNK_RECORD_LIMIT = 100;

    /**
     * [BR-COPY-VERIFY] 目标侧丢失区块：ERROR 级 + 精确坐标 + 原因，坐标计入丢失台账。
     * 与「源区块损坏」区分开——这类是副本没落上，源地图本身是好的。
     * 多线程共享一份队列，size 判断只是粗略限流，宁可多记不可无界增长。
     */
    private static void noteLostChunk(CopyState st, int chunkX, int chunkZ, String fileName, String reason) {
        st.lost.incrementAndGet();
        if (st.lostChunks.size() < LOST_CHUNK_RECORD_LIMIT) {
            st.lostChunks.add(chunkX + "," + chunkZ);
        }
        BattleRoyaleMod.LOGGER.error("[BR-COPY-SAFE] 区块 {},{} 写入游戏维度 {} 失败（{}），已跳过；"
                        + "源地图该区块是好的，可凭此坐标手动修补副本（地图 {}）",
                chunkX, chunkZ, fileName, reason, st.mapId);
    }

    /**
     * [BR-COPY-SAFE] 坏区块提示：同一次复制最多打印 {@value #BAD_CHUNK_LOG_LIMIT} 条，
     * 其余只累计进 badChunks 汇总，绝不让一个坏 region 文件把日志刷满。
     * 计数用 AtomicInteger：分片复制现在是多线程并发，提示限频也要线程安全。
     */
    private static void noteBadChunk(String mapId, int chunkX, int chunkZ, String reason, AtomicInteger logged) {
        if (logged.incrementAndGet() > BAD_CHUNK_LOG_LIMIT) {
            if (logged.get() == BAD_CHUNK_LOG_LIMIT + 1) {
                BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 地图 {} 后续坏区块不再逐条打印，最后统一汇总", mapId);
            }
            return;
        }
        BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 跳过损坏源区块 {},{}：源数据异常（{}），已跳过，复制线程继续（地图 {}）",
                chunkX, chunkZ, reason, mapId);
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
            GameMap map = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), GameMap.class);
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
        public final String error;
        public final boolean skipped;
        public final boolean fatal;

        private CopyOutcome(int copied, String error, boolean skipped, boolean fatal) {
            this.copied = copied;
            this.error = error;
            this.skipped = skipped;
            this.fatal = fatal;
        }

        static CopyOutcome ok(int copied) {
            return new CopyOutcome(copied, null, false, false);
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

    /**
     * 逐区块复制选区覆盖的区块（方案 B：按区块 NBT 读写）；源存档保持不变。
     *
     * <p>旧实现是"整个 .mca region 文件复制"（方案 A）：一个 .mca 覆盖 32×32=1024 个区块，
     * 只要选区碰到该文件边界，整个文件（含选区外最多 1023 个区块）都会被复制进游戏维度，
     * 表现为"创建游戏维度却把编辑维度生成过的地形全带过来了"。
     * 现在改为用原版 {@link RegionFile} 打开源文件、只读选区覆盖的区块的 NBT，
     * 再逐个写入目标维度对应的 .mca——选区外的区块不落盘，由游戏维度的虚空生成器补空气。
     *
     * <p>负坐标用 {@link Math#floorDiv} 换算区块/region 索引（向下取整，不是截断），
     * 不会出现偏移一个区块的问题。
     *
     * <p>[BR-COPY-SAFE] 丢区块防线（实机反馈"大地图偶发丢区块"的治理）：
     * <ul>
     *   <li>每个区块的写出流逐个 try-with-resources 关闭；分片收尾时显式
     *       {@code writer.flush()} + {@code close()}，句柄释放、数据落盘才算完成；</li>
     *   <li>坏区块（region 截断 / 外部 .mcc 缺失 / 头损坏）抛 IOException 就地捕获、
     *       打 {@code [BR-COPY-SAFE] 跳过损坏源区块 X,Z：…} 后继续，绝不让复制线程崩溃退出；</li>
     *   <li>超大区块数据 1.18+ 存在外部 {@code c.x.z.mcc} 流文件里——读写都走原版
     *       RegionFile，它会自动把超限区块写到目标目录的同名 .mcc、读源时也自动带回 .mcc，
     *       因此逐区块 NBT 复制天然把 .mcc 一并带走，不会复制完变"空气"（收尾会统计目标 .mcc 数量核验）；</li>
     *   <li>多线程按【region 分片】并行：一个 .mca（及它的 .mcc）从开到关只被一个线程独占读写，
     *       文件之间互不重叠，共享计数全部用原子类；</li>
     *   <li>[BR-COPY-VERIFY] 每个区块写出后立刻在目标 RegionFile 上 hasChunk() 复核：
     *       原版 writeChunk 对个别失败（外部 .mcc 改名失败、扇区分配异常）不抛异常只打自己的
     *       日志，扇区表里却没登记该区块——复核不通过就 ERROR 记录坐标清单（最多
     *       {@value #LOST_CHUNK_RECORD_LIMIT} 个，写进完成标记文件），绝不按成功计数；
     *       单区块写失败只跳过该区块，连续 {@value #WRITE_FATAL_STREAK} 个失败才升级判定
     *       磁盘级致命故障——旧逻辑一个坏区块会把整次复制剩余分片全部带走；</li>
     *   <li>全部成功后才写 {@value #COPY_MARKER} 完成标记；目标里有 .mca 但没有标记
     *       = 上次复制到一半被打断的半成品 → 清掉重拷。这是"偶发丢区块"的主根因：
     *       以前只看 .mca 存在就认为"数据已复制过"，一次中断会永久留下缺一片的地图。</li>
     * </ul>
     *
     * <p>写盘侧致命故障（磁盘满 / 目录不可写 / 文件句柄耗尽）会被标记 fatal：
     * 复制立即中止、目标【不写完成标记】，调用方收到 {@code outcome.fatal == true}
     * 时应该提示"检查服务器磁盘空间"，而且绝不能继续挂载这个残缺维度。
     *
     * <p>[BR-COPY-PROGRESS] {@code progress} 非空时，每处理完一个 region 分片回调一次
     * （含源缺失 / 坏块跳过的分片——分片总数固定，进度条不会卡住不动）。
     * 回调发生在复制工作线程上，实现方自己转回主线程。
     *
     * <p>每一步都打 [BR-COPY-DIAG] 诊断日志（源/目标绝对路径、选区区块范围、
     * 复制区块数 vs 选区覆盖区块数、源缺失区块数、旧方案会多复制多少）。
     * 一个区块都复制不到时返回带原因的错误，而不是静默返回 0——静默 0 会让游戏维度
     * 建成一片全虚空，玩家进去什么也看不到。
     *
     * <p>注意：1.18+ 的实体数据单独存在存档 entities/ 目录，本方法只复制区块
     * （方块/方块实体/高度图等都在区块 NBT 里）；复制是后台 IO 线程的文件级读取，
     * 与编辑维度的自动保存并发时个别区块可能读到写一半的数据，会被按坏区块跳过并告警。
     */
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
        if (selectionChunks <= 0) {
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
                        .anyMatch(p -> p.getFileName().toString().endsWith(".mca"));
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
        List<int[]> tiles = new ArrayList<>();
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
        CopyState st = new CopyState(mapId, sourceRegion, destinationRegion,
                minChunkX, maxChunkX, minChunkZ, maxChunkZ);
        AtomicInteger doneCounter = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(
                parallelism, r -> {
                    Thread t = new Thread(r, "battleroyale-region-copy");
                    t.setDaemon(true);
                    return t;
                });
        try {
            for (int[] tile : tiles) {
                pool.execute(() -> {
                    int done = 0;
                    try {
                        copyOneRegionFile(st, tile[0], tile[1]);
                    } catch (Throwable unexpected) {
                        // 兜底：单分片的任何意外都不能带走线程池里其它分片，更不能吞掉进度回调。
                        BattleRoyaleMod.LOGGER.error("[BR-COPY-SAFE] region 分片 r.{}.{} 复制出现未预期异常（已隔离）",
                                tile[0], tile[1], unexpected);
                    } finally {
                        done = doneCounter.incrementAndGet();
                    }
                    if (progress != null) {
                        try {
                            progress.onRegionFileDone(done, totalTiles);
                        } catch (Throwable ignored) {
                            // 进度回调实现出错不影响复制本身。
                        }
                    }
                });
            }
        } finally {
            pool.shutdown();
        }
        boolean terminated = false;
        try {
            terminated = pool.awaitTermination(COPY_AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!terminated) {
            pool.shutdownNow();
            return CopyOutcome.fail("游戏维度生成失败：区块复制超时/被中断（服务器关闭？），本次中止；"
                    + "缺少完成标记的半成品会在下次进入时自动重拷。", st.copied.get());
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
                        + "（源未生成 {} 个、损坏源区块跳过 {} 个、目标写入丢失 {} 个）；"
                        + "实际写出目标 region 文件 {} 个：{}",
                st.copied.get(), selectionChunks, st.missing.get(), st.bad.get(), st.lost.get(),
                writtenSorted.size(), writtenSorted);
        if (st.lost.get() > 0) {
            // [BR-COPY-VERIFY] 坑洞排查两条路：源缺失/损坏看 [BR-COPY-SAFE] 跳过损坏源区块；
            // 目标写入失败看这里的坐标清单——源地图是好的，需手动修补副本。
            BattleRoyaleMod.LOGGER.error("[BR-COPY-SAFE] 本次复制有 {} 个区块【写入游戏维度失败】"
                            + "（源区块本身完好，非源缺失）；最多 {} 个坐标：{}{}",
                    st.lost.get(), LOST_CHUNK_RECORD_LIMIT, st.lostChunks,
                    st.lost.get() > LOST_CHUNK_RECORD_LIMIT ? "（其余省略）" : "");
        }
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 目标 region 目录核验：共 {} 个 .mca、{} 个 .mcc 外部超大区块流"
                        + "（.mcc 由原版 RegionFile 随区块自动写出，与 .mca 配套，不会复制或读取缺失导致区块变空气）",
                destMca, destMcc);
        BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 对比旧方案（整 region 文件复制）：选区与源存档的 {} 个 .mca 相交"
                        + "（合计约 {} MB，每个文件最多含 1024 个区块），旧粒度会把相交文件里选区外的区块一并复制；"
                        + "新粒度按区块复制，选区外区块保持虚空",
                st.intersectFiles.get(), st.intersectBytes.get() / (1024 * 1024));
        if (st.copied.get() == 0) {
            String error = "游戏维度生成失败：选区范围内一个已生成区块都没复制到——选区覆盖区块 X "
                    + minChunkX + "~" + maxChunkX + "，Z " + minChunkZ + "~" + maxChunkZ
                    + "（源未生成 " + st.missing.get() + " 个）。"
                    + "说明圈选的区域在编辑维度里没有真正生成过（没进过 / 没加载过），请圈一个已生成的地块再保存。";
            BattleRoyaleMod.LOGGER.error("[BR-COPY-DIAG] {}", error);
            return CopyOutcome.fail(error);
        }
        // [BR-COPY-SAFE] 全部成功：写完成标记。没有这个标记的目录会被下次复制判定为半成品并重拷。
        try {
            Files.writeString(destinationRegion.resolve(COPY_MARKER),
                    "copied=" + st.copied.get()
                            + "\nsrcMissing=" + st.missing.get()
                            + "\nsrcBadSkipped=" + st.bad.get()
                            + "\ndestWriteLost=" + st.lost.get()
                            + (st.lost.get() > 0 ? "\nlostChunks=" + st.lostChunks : "")
                            + "\nat=" + java.time.Instant.now() + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 数据本身已复制完整，只是标记没写上：本次照常成功，但下次重启可能被判定不完整重拷一次。
            BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 完成标记 {} 写入失败（本次数据已完整，"
                    + "但下次进入可能被视为残缺而重新复制一遍）：{}", COPY_MARKER, e.toString());
        }
        return CopyOutcome.ok(st.copied.get());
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
            try {
                if (Files.deleteIfExists(p)) {
                    deleted++;
                }
            } catch (IOException e) {
                BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 残留区块文件 {} 删除失败：{}", p, e.toString());
            }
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
        final String mapId;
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
        final AtomicInteger badLogged = new AtomicInteger();
        /**
         * [BR-COPY-VERIFY] 目标侧写入丢失数：写出流 close 后在目标 RegionFile 上
         * hasChunk() 复核不通过、或单区块写出抛 IOException 的区块。这类区块【不是源坏了】，
         * 是这一份副本没落上，坐标单独记录，方便管理员回源地图手动修补。
         */
        final AtomicInteger lost = new AtomicInteger();
        final ConcurrentLinkedQueue<String> lostChunks = new ConcurrentLinkedQueue<>();
        final AtomicInteger intersectFiles = new AtomicInteger();
        final AtomicLong intersectBytes = new AtomicLong();
        final ConcurrentLinkedQueue<String> writtenFiles = new ConcurrentLinkedQueue<>();
        /** 写盘侧致命故障（磁盘满等）：置位后剩余分片直接跳过，本次复制判定失败且绝不写完成标记。 */
        final AtomicBoolean writeAborted = new AtomicBoolean();
        final AtomicReference<String> fatalMessage = new AtomicReference<>();

        CopyState(String mapId, Path sourceRegion, Path destinationRegion,
                  int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ) {
            this.mapId = mapId;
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
    private static void copyOneRegionFile(CopyState st, int rx, int rz) {
        String fileName = "r." + rx + "." + rz + ".mca";
        if (st.writeAborted.get()) {
            return; // 已有致命故障（磁盘满等），剩余分片不再尝试
        }
        Path source = st.sourceRegion.resolve(fileName);
        // 本 region 分片与选区的区块交集（选区可能只盖住分片一角）
        int cxLo = Math.max(st.minChunkX, rx * 32);
        int cxHi = Math.min(st.maxChunkX, rx * 32 + 31);
        int czLo = Math.max(st.minChunkZ, rz * 32);
        int czHi = Math.min(st.maxChunkZ, rz * 32 + 31);
        long tileChunks = ((long) cxHi - cxLo + 1) * ((long) czHi - czLo + 1);
        if (!Files.isRegularFile(source)) {
            // 整个分片在源存档里不存在 = 编辑维度从没生成过这片区块
            st.missing.addAndGet(tileChunks);
            BattleRoyaleMod.LOGGER.info("[BR-COPY-DIAG] 源 region 文件 {} 不存在，跳过（{} 个区块记为未生成）",
                    fileName, tileChunks);
            return;
        }
        st.intersectFiles.incrementAndGet();
        try {
            st.intersectBytes.addAndGet(Files.size(source));
        } catch (IOException ignored) {
        }
        // [BR-COPY-SAFE] 先体检：扇区表读不出来的 region 整片跳过，坏区块按区块跳过，
        // 绝不让一个坏文件把整次重建带走，也不给原版刷 ERROR 的机会。
        RegionHealthProbe probe;
        try {
            probe = RegionHealthProbe.open(source);
        } catch (Throwable openError) {
            BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 源 region 文件 {} 扇区表读不出来，整片跳过：{}",
                    fileName, openError.toString());
            st.missing.addAndGet(tileChunks);
            return;
        }
        int writtenHere = 0;
        int writeStreak = 0;
        RegionFile writer = null;
        boolean writeFailed = false;
        try (RegionFile reader = new RegionFile(source, st.sourceRegion, false)) {
            int ioThrottle = 0;
            chunks:
            for (int cx = cxLo; cx <= cxHi; cx++) {
                for (int cz = czLo; cz <= czHi; cz++) {
                    // [BR-LAG] 限速让位：每 COPY_IO_YIELD_CHUNKS 个区块睡 COPY_IO_YIELD_MS 毫秒。
                    // 复制线程不让位时，局域网房主那台机器会连续几百毫秒读不到磁盘 / 抢不到 CPU，
                    // 表现成整台机器"顿住"，另一台机器的连接就可能被 TCP 判超时。
                    if (++ioThrottle >= COPY_IO_YIELD_CHUNKS) {
                        ioThrottle = 0;
                        try {
                            Thread.sleep(COPY_IO_YIELD_MS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break chunks; // 被中断（关服/超时）时保留已写数据，收尾照常 flush
                        }
                    }
                    if (st.writeAborted.get()) {
                        writeFailed = true;
                        break chunks;
                    }
                    ChunkPos pos = new ChunkPos(cx, cz);
                    CompoundTag nbt;
                    try {
                        String problem = probe.problem(cx, cz, st.sourceRegion);
                        if (problem != null) {
                            noteBadChunk(st.mapId, cx, cz, problem, st.badLogged);
                            st.bad.incrementAndGet();
                            continue;
                        }
                        if (!reader.hasChunk(pos)) {
                            st.missing.incrementAndGet();
                            continue;
                        }
                        try (DataInputStream in = reader.getChunkDataInputStream(pos)) {
                            if (in == null) {
                                st.missing.incrementAndGet();
                                continue;
                            }
                            nbt = NbtIo.read(in);
                        }
                    } catch (IOException | RuntimeException e) {
                        // 读侧损坏（stream is truncated 等）：按坏区块跳过，复制线程继续。
                        st.bad.incrementAndGet();
                        noteBadChunk(st.mapId, cx, cz, e.toString(), st.badLogged);
                        continue;
                    }
                    if (nbt == null) {
                        st.missing.incrementAndGet();
                        continue;
                    }
                    if (writer == null) {
                        // 延迟创建目标文件：该分片一个区块都没复制到时不留下空 .mca。
                        // directory 传目标 region 目录 = 超限区块的 c.x.z.mcc 外部流落进同一目录。
                        try {
                            writer = new RegionFile(st.destinationRegion.resolve(fileName),
                                    st.destinationRegion, false);
                        } catch (IOException | RuntimeException e) {
                            st.fatal("[BR-COPY-SAFE] 目标 region 文件 " + fileName + " 创建失败"
                                    + "（磁盘已满或目录不可写？）：" + e);
                            writeFailed = true;
                            break chunks;
                        }
                    }
                    try (DataOutputStream out = writer.getChunkDataOutputStream(pos)) {
                        NbtIo.write(nbt, out);
                        // try-with-resources 的 out.close() 即把该区块整体（5 字节头 + 压缩流）
                        // 交给原版 writeChunk：超过 255 个扇区的超大区块（高楼大厦那种）会被
                        // 原版自动改写进外置 c.x.z.mcc 流并在扇区表打最高位标记，读侧同理自动带回——
                        // 这就是逐区块 NBT 复制天然覆盖 .mcc、不需要自己碰 .mca 二进制头的原因。
                    } catch (IOException | RuntimeException e) {
                        // 单区块写失败只丢这一个区块，绝不牵连整次复制：
                        // 旧逻辑一个区块抛异常就把剩余所有 region 分片全部跳过，
                        // 这正是「偶发一大片掉区块」的放大器。现在记 ERROR + 坐标后继续；
                        // 只有【连续】多次写失败才判定磁盘级故障（磁盘满/目录不可写）中止。
                        noteLostChunk(st, cx, cz, fileName, "写出抛异常：" + e);
                        writeStreak++;
                        if (writeStreak >= WRITE_FATAL_STREAK) {
                            st.fatal("[BR-COPY-SAFE] " + fileName + " 已连续 " + writeStreak
                                    + " 个区块写入失败，判定为磁盘级故障（磁盘已满或目录不可写），中止剩余分片");
                            writeFailed = true;
                            break chunks;
                        }
                        continue;
                    }
                    writeStreak = 0;
                    // [BR-COPY-VERIFY] 数据完整性校验：原版 writeChunk 对个别失败（外部 .mcc
                    // 临时文件改名失败、扇区表分配异常）并不向我们抛异常——close() 正常返回，
                    // 但扇区表里根本没这个区块。写完立刻在目标 RegionFile 上 hasChunk() 复核，
                    // 不通过就 ERROR + 记坐标，绝不按成功计数，这是保证「报成功=区块真在」的底线。
                    if (!writer.hasChunk(pos)) {
                        noteLostChunk(st, cx, cz, fileName,
                                "写出流程无异常，但目标 hasChunk() 复核失败（扇区表未登记该区块）");
                        continue;
                    }
                    st.copied.incrementAndGet();
                    writtenHere++;
                }
            }
            if (writer != null && !writeFailed && !st.writeAborted.get()) {
                // [BR-COPY-SAFE] 分片收尾：显式 flush（区块缓冲 + 扇区表头落盘），随后 finally 里 close。
                try {
                    writer.flush();
                } catch (IOException | RuntimeException e) {
                    st.fatal("[BR-COPY-SAFE] 目标 region 文件 " + fileName + " flush 刷盘失败"
                            + "（磁盘已满？）：" + e);
                    writeFailed = true;
                }
            }
        } catch (IOException | RuntimeException regionError) {
            if (st.writeAborted.get()) {
                writeFailed = true; // 写侧已判 fatal，这里只是异常向外传播的余波
            } else {
                // 单个源 region 文件级故障：整片跳过，不让它把整次重建带走。
                st.missing.addAndGet(tileChunks);
                BattleRoyaleMod.LOGGER.warn("[BR-COPY-SAFE] 源 region 文件 {} 打开或读取失败，整片跳过（{} 个区块记为未复制）：{}",
                        fileName, tileChunks, regionError.toString());
            }
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException | RuntimeException e) {
                    if (!st.writeAborted.get()) {
                        st.fatal("[BR-COPY-SAFE] 目标 region 文件 " + fileName + " close 释放失败"
                                + "（数据可能未完整落盘）：" + e);
                    }
                }
            }
            probe.close();
        }
        if (writtenHere > 0 && !writeFailed) {
            st.writtenFiles.add(fileName + "（" + writtenHere + " 个区块）");
        }
    }
}
