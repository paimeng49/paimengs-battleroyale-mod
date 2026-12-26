package com.paimeng.battleroyale.map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 比赛副本的 MTR 磁盘准备，不参与区块复制和编辑世界迁移。 */
final class RoomMtrCopy {
    private static final Logger LOGGER = LoggerFactory.getLogger("battleroyale");
    private static final Path MARKER = Path.of(".br-mtr-copy-complete");
    private static final List<String> CATEGORIES = List.of("station", "route", "rail", "train", "depot", "vehicle");

    private RoomMtrCopy() {}

    static int prepare(String archivePath, Path target, String dimension) {
        target = target.toAbsolutePath().normalize();
        Path source = null;
        Snapshot before;
        try {
            if (archivePath != null && !archivePath.isBlank()) {
                source = Path.of(archivePath).resolve("mtr/minecraft/overworld").toAbsolutePath().normalize();
            }
            LOGGER.info("[BR-MTR] 复制前：维度={}，源={}，目标={}", dimension, source, target);
            before = source == null ? null : scan(source);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[BR-MTR] 源目录读取失败：{}", source, e);
            return 0;
        }

        report("复制前源", source, before);
        Snapshot existing;
        try {
            existing = scan(target);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[BR-MTR] 目标目录读取失败：{}", target, e);
            return 0;
        }
        report("复制前目标", target, existing);
        if (before == null || before.files().isEmpty()) {
            LOGGER.info("[BR-MTR] 源目录{}，跳过复制：{}", before == null ? "缺失" : "为空", source);
            if (existing != null && !existing.files().isEmpty()) {
                LOGGER.warn("[BR-MTR] 目标已有残留文件，缺少源数据，无法核验：{}", target);
            }
            return 0;
        }
        if (source.startsWith(target) || target.startsWith(source)) {
            LOGGER.warn("[BR-MTR] 源与目标重叠，拒绝复制：{} -> {}", source, target);
            return 0;
        }

        Path marker = target.resolve(MARKER);
        if (matches(before, existing) && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.info("[BR-MTR] 创建 ServerLevel 前确认目录和文件清单一致，复用：维度={}，目标={}", dimension, target);
            return 0;
        }
        if (existing != null) {
            LOGGER.warn("[BR-MTR] 目标为空或未通过完整性校验，将替换此维度的铁路目录：{}", target);
        }

        Path staging = null;
        try {
            Files.createDirectories(target.getParent());
            staging = Files.createTempDirectory(target.getParent(), ".br-mtr-copy-");
            // 相对路径从源 overworld 目录内部起算，不把 minecraft/overworld 自身套进房间目录。
            for (Path relative : before.directories()) {
                Files.createDirectories(staging.resolve(relative));
            }
            for (Path relative : before.files().keySet()) {
                Files.copy(source.resolve(relative), staging.resolve(relative));
            }
            Snapshot copied = scan(staging);
            if (!matches(before, copied)) {
                throw new IOException("复制结果与源目录清单不一致");
            }
            Files.createFile(staging.resolve(MARKER));
            if (existing != null) {
                // 先移除旧标记，即使清理中断，也不能把旧目录当作完整副本。
                Files.deleteIfExists(marker);
                delete(target);
            }
            Files.move(staging, target);
            staging = null;
            Snapshot installed = scan(target);
            report("复制后目标（实际落盘）", target, installed);
            if (!matches(before, installed) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(marker);
                throw new IOException("房间目标目录未通过落盘校验");
            }
            LOGGER.info("[BR-MTR] 已在创建 ServerLevel 前确认落盘：维度={}，{} -> {}",
                    dimension, source, target);
            return installed.files().size();
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[BR-MTR] 复制失败，继续创建游戏维度：{} -> {}", source, target, e);
            return 0;
        } finally {
            if (staging != null) {
                try {
                    delete(staging);
                } catch (IOException | RuntimeException e) {
                    LOGGER.warn("[BR-MTR] 临时复制目录清理失败：{}", staging, e);
                }
            }
        }
    }

    private static Snapshot scan(Path root) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return null;
        }
        if (!attrs.isDirectory()) throw new IOException("不是实际目录：" + root);
        Map<Path, Long> files = new LinkedHashMap<>();
        Set<Path> directories = new LinkedHashSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes info) {
                if (!dir.equals(root)) directories.add(root.relativize(dir));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes info) throws IOException {
                Path relative = root.relativize(path);
                if (!info.isRegularFile()) throw new IOException("不是普通文件：" + path);
                if (!relative.equals(MARKER)) files.put(relative, info.size());
                return FileVisitResult.CONTINUE;
            }
        });
        return new Snapshot(files, directories, files.values().stream().mapToLong(Long::longValue).sum());
    }

    private static boolean matches(Snapshot source, Snapshot target) {
        return target != null && !target.files().isEmpty() && source.bytes() == target.bytes()
                && source.files().equals(target.files()) && source.directories().equals(target.directories());
    }

    private static void report(String stage, Path path, Snapshot snapshot) {
        Map<String, Integer> categories = new LinkedHashMap<>();
        CATEGORIES.forEach(category -> categories.put(category, 0));
        categories.put("other", 0);
        if (snapshot != null) {
            for (Path relative : snapshot.files().keySet()) {
                String folder = relative.getName(0).toString().toLowerCase(Locale.ROOT);
                String category = CATEGORIES.stream().filter(name -> folder.equals(name)
                        || folder.equals(name + "s") || folder.startsWith(name + "_")).findFirst().orElse("other");
                categories.merge(category, 1, Integer::sum);
            }
        }
        LOGGER.info("[BR-MTR] {}：路径={}，文件数={}，总字节数={}，按一级目录分类={}",
                stage, path, snapshot == null ? 0 : snapshot.files().size(), snapshot == null ? 0 : snapshot.bytes(), categories);
    }

    private static void delete(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private record Snapshot(Map<Path, Long> files, Set<Path> directories, long bytes) {}
}
