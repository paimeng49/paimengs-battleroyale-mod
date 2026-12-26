package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.map.GameWorldManager;
import com.paimeng.battleroyale.map.MapManager;
import com.paimeng.battleroyale.network.MapTileResponsePayload;
import com.paimeng.battleroyale.network.MapTileSync;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;

import java.util.BitSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 主线程缓存：房间只拥有请求窗口，mapId 拥有可共享的地形纹理。 */
public final class ClientMapCache {
    private static final int TILE = MapTileResponsePayload.TILE_SIZE;
    private static final int PAGE_TILES = 4;
    private static final int PAGE = TILE * PAGE_TILES;
    private static final int MAX_MAPS = 4;
    private static final int MAX_PAGES = Math.max(9, Math.min(64,
            Integer.getInteger("battleroyale.map.cachePages", 24)));
    private static final int MAX_IN_FLIGHT = 16;
    private static final long SEND_INTERVAL_MS = 40;
    private static final long RETRY_MS = 5000;
    private static final long JOIN_GRACE_MS = 3000;
    private static final long VIEW_TTL_MS = 500;
    private static final int MISSING = MapBaseTexture.argbToRgba(0xFF1A1A1A);
    private static final Map<String, Base> BASES = new LinkedHashMap<>(8, 0.75f, true);
    private static final Map<Integer, Long> PENDING = new LinkedHashMap<>();

    private static ClientLevel roomWorld;
    private static String activeId = "";
    private static Base active;
    private static long joinedAt, lastSend, lastView, lastLog;
    private static int left, top, right, bottom, nearLeft, nearTop, nearRight, nearBottom;
    private static boolean overviewOnly;
    private static boolean verifyShared;
    private static int releasedPages;

    private ClientMapCache() {}

    public static void registerClient() {
        ClientPlayNetworking.registerGlobalReceiver(MapTileSync.RESPONSE_CHANNEL, (client, handler, buf, sender) -> {
            try {
                MapTileResponsePayload payload = MapTileResponsePayload.read(buf);
                client.execute(() -> {
                    if (client.getConnection() == handler) apply(client, payload);
                });
            } catch (RuntimeException e) {
                BattleRoyaleMod.LOGGER.warn("[BR-MAP-CACHE] Tile 响应解码失败", e);
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(ClientMapCache::tick);
    }

    private static void updateRoom(Minecraft client) {
        ClientLevel world = client.level;
        if (roomWorld != world) {
            roomChanged();
            roomWorld = world;
        }
        if (world == null || !GameWorldManager.isGameWorld(world.dimension())) return;
        String id = ClientLootPointsState.mapId();
        if (id == null || id.isEmpty()) return;
        if (!id.equals(activeId) && MapManager.safeId(id).toLowerCase(Locale.ROOT)
                .equals(GameWorldManager.mapPath(world.dimension().location().getPath()))) {
            roomChanged();
            activeId = id;
            active = BASES.get(id);
            joinedAt = time();
            if (active != null) {
                verifyShared = true;
                report("同 mapId 共享命中", id);
            }
        }
    }

    /** 原有房间切换通知只清请求，不清共享地形。实际回大厅时回收高清页。 */
    public static void roomChanged() {
        active = null;
        activeId = "";
        joinedAt = lastSend = lastView = 0;
        PENDING.clear();
        verifyShared = false;
    }

    private static void apply(Minecraft client, MapTileResponsePayload payload) {
        updateRoom(client);
        if (activeId.isEmpty() || !activeId.equals(payload.mapId())) return;
        int x = payload.tileX(), z = payload.tileZ();
        if (x < 0 || x >= 256 || z < 0 || z >= 256) return;
        int code = z * 256 + x;
        if (!PENDING.containsKey(code)) return;
        if (!payload.present()) {
            if (active == null) PENDING.remove(code); // 首包保持每秒探测一次，正常窗口由超时重试限速。
            return;
        }
        PENDING.remove(code);
        Meta meta = new Meta(payload.originX(), payload.originZ(), payload.step(),
                payload.imageWidth(), payload.imageHeight(), payload.tileSize());
        if (meta.step() <= 0 || meta.tileSize() != TILE || x >= meta.cols() || z >= meta.rows()
                || payload.width() != Math.min(TILE, meta.imageWidth() - x * TILE)
                || payload.height() != Math.min(TILE, meta.imageHeight() - z * TILE)) return;
        if (code == 0) verifyShared = false;
        if (active == null || !active.meta.equals(meta)) {
            if (active != null) {
                active.close();
                report("释放旧版底图", activeId);
            }
            active = new Base(meta);
            BASES.put(activeId, active);
            lastView = 0;
            PENDING.clear();
            while (BASES.size() > MAX_MAPS) {
                var it = BASES.entrySet().iterator();
                var eldest = it.next();
                eldest.getValue().close();
                it.remove();
                report("释放最久未用地图", eldest.getKey());
            }
        }
        if (time() - lastView > VIEW_TTL_MS || x < nearLeft || x >= nearRight
                || z < nearTop || z >= nearBottom) return;
        try {
            active.upload(payload, code, !overviewOnly);
            long now = time();
            if (now - lastLog >= 5000) {
                lastLog = now;
                report("底图进度", activeId);
            }
        } catch (RuntimeException e) {
            long now = time();
            if (now - lastLog >= 5000) {
                lastLog = now;
                BattleRoyaleMod.LOGGER.warn("[BR-MAP-CACHE] 底图纹理上传失败 mapId={}", activeId, e);
            }
            PENDING.put(code, now);
        }
    }

    private static void tick(Minecraft client) {
        updateRoom(client);
        long now = time();
        boolean fullscreen = client.screen instanceof FullscreenMapScreen;
        boolean visible = fullscreen || (client.screen == null && !client.options.hideGui
                && !client.options.renderDebug);
        for (Base base : BASES.values()) {
            releasedPages += base.trim(base == active && visible && now - lastView <= VIEW_TTL_MS && !overviewOnly);
        }
        if (releasedPages > 0 && (now - lastLog >= 5000 || active == null || !visible)) {
            lastLog = now;
            report("释放高清页：" + releasedPages, activeId);
            releasedPages = 0;
        }
        if (!visible || client.player == null || activeId.isEmpty() || now - joinedAt < JOIN_GRACE_MS) return;
        PENDING.values().removeIf(sent -> now - sent >= RETRY_MS);
        if (now - lastSend < SEND_INTERVAL_MS || PENDING.size() >= MAX_IN_FLIGHT) return;
        if (active == null) {
            if (now - lastSend >= 1000 && !PENDING.containsKey(0)) send(0, now);
            return;
        }
        if (verifyShared && !PENDING.containsKey(0)) {
            send(0, now);
            return;
        }
        if (now - lastView > VIEW_TTL_MS || left >= right || top >= bottom) return;
        int code = nearestMissing(left, top, right, bottom);
        if (code < 0) code = nearestMissing(nearLeft, nearTop, nearRight, nearBottom);
        if (code >= 0) send(code, now);
    }

    private static void send(int code, long now) {
        PENDING.put(code, now);
        lastSend = now;
        MapTileSync.requestTile(activeId, code % 256, code / 256);
    }

    private static int nearestMissing(int l, int t, int r, int b) {
        int best = -1, bestDist = Integer.MAX_VALUE;
        for (int z = t; z < b; z++) {
            for (int x = l; x < r; x++) {
                int code = z * 256 + x;
                if (overviewOnly ? active.overviewTiles.get(code) : active.hasDetail(x, z, code)) continue;
                if (PENDING.containsKey(code)) continue;
                int dx = 2 * x - left - right + 1, dz = 2 * z - top - bottom + 1;
                int distance = dx * dx + dz * dz;
                if (distance < bestDist) {
                    best = code;
                    bestDist = distance;
                }
            }
        }
        return best;
    }

    static void draw(GuiGraphics graphics, Meta meta, int l, int t, int r, int b, double zoom,
                     boolean fullscreen) {
        if (active == null || active.meta != meta) return;
        left = Math.max(0, Math.min(meta.cols(), Math.floorDiv(l, TILE)));
        top = Math.max(0, Math.min(meta.rows(), Math.floorDiv(t, TILE)));
        right = Math.max(0, Math.min(meta.cols(), Math.floorDiv(r - 1, TILE) + 1));
        bottom = Math.max(0, Math.min(meta.rows(), Math.floorDiv(b - 1, TILE) + 1));
        lastView = time();
        nearLeft = Math.max(0, left - 1);
        nearTop = Math.max(0, top - 1);
        nearRight = Math.min(meta.cols(), right + 1);
        nearBottom = Math.min(meta.rows(), bottom + 1);
        int pageCount = ((nearRight + PAGE_TILES - 1) / PAGE_TILES - nearLeft / PAGE_TILES)
                * ((nearBottom + PAGE_TILES - 1) / PAGE_TILES - nearTop / PAGE_TILES);
        overviewOnly = pageCount > MAX_PAGES || (fullscreen && zoom * active.stride <= 1.0);
        if (left >= right || top >= bottom) return;
        if (active.overview != null) {
            MapBaseTexture image = active.overview;
            // 只压缩末尾不足一格的边缘，不拉伸整幅图，避免地形与标记逐渐错位。
            int stride = active.stride;
            int fullX = meta.imageWidth() / stride, fullZ = meta.imageHeight() / stride;
            int edgeX = meta.imageWidth() % stride, edgeZ = meta.imageHeight() % stride;
            blitOverview(graphics, image, 0, 0, fullX * stride, fullZ * stride, 0, 0, fullX, fullZ);
            blitOverview(graphics, image, fullX * stride, 0, edgeX, fullZ * stride, fullX, 0, 1, fullZ);
            blitOverview(graphics, image, 0, fullZ * stride, fullX * stride, edgeZ, 0, fullZ, fullX, 1);
            blitOverview(graphics, image, fullX * stride, fullZ * stride, edgeX, edgeZ, fullX, fullZ, 1, 1);
        }
        if (!overviewOnly) {
            for (int pz = top / PAGE_TILES; pz <= (bottom - 1) / PAGE_TILES; pz++) {
                for (int px = left / PAGE_TILES; px <= (right - 1) / PAGE_TILES; px++) {
                    Page page = active.pages.get(pz * 64 + px);
                    if (page == null) continue;
                    var image = page.texture;
                    graphics.blit(image.location, px * PAGE, pz * PAGE, 0, 0,
                            image.width, image.height, image.width, image.height);
                }
            }
        }
    }

    private static void blitOverview(GuiGraphics graphics, MapBaseTexture texture, int x, int y,
                                     int w, int h, int u, int v, int uw, int vh) {
        if (w > 0 && h > 0) graphics.blit(texture.location, x, y, w, h, u, v, uw, vh, texture.width, texture.height);
    }

    static Meta currentMeta() {
        updateRoom(Minecraft.getInstance());
        return active == null ? null : active.meta;
    }

    public static int size() {
        return active == null ? 0 : active.overviewTiles.cardinality();
    }

    public static void clear() {
        for (Base base : BASES.values()) base.close();
        BASES.clear();
        roomChanged();
        roomWorld = null;
        report("断线释放全部底图", "");
    }

    private static long time() { return System.nanoTime() / 1_000_000L; }

    private static void report(String action, String id) {
        long bytes = 0;
        int pages = 0, tiles = 0;
        for (Base base : BASES.values()) {
            if (base.overview != null) bytes += base.overview.bytes();
            tiles += base.overviewTiles.cardinality();
            pages += base.pages.size();
            for (Page page : base.pages.values()) bytes += page.texture.bytes();
        }
        BattleRoyaleMod.LOGGER.info("[BR-MAP-CACHE] {} mapId={} 地图={}/{} 高清页={}/{} 总览采样Tile={} GPU估计={} KiB",
                action, id, BASES.size(), MAX_MAPS, pages, MAX_PAGES, tiles, (bytes + 1023) / 1024);
    }

    private record Page(MapBaseTexture texture, BitSet tiles) {}

    private static final class Base {
        final Meta meta;
        final int stride;
        final BitSet overviewTiles = new BitSet();
        final Map<Integer, Page> pages = new LinkedHashMap<>(16, 0.75f, true);
        MapBaseTexture overview;

        Base(Meta meta) {
            this.meta = meta;
            int scale = 4;
            while (Math.max(meta.imageWidth(), meta.imageHeight()) > 512 * scale) scale *= 2;
            stride = scale;
        }

        boolean hasDetail(int x, int z, int code) {
            Page page = pages.get((z / PAGE_TILES) * 64 + x / PAGE_TILES);
            return page != null && page.tiles.get(localTile(x, z));
        }

        private static int localTile(int x, int z) {
            return (z % PAGE_TILES) * PAGE_TILES + x % PAGE_TILES;
        }

        void upload(MapTileResponsePayload data, int code, boolean detail) {
            int x = data.tileX(), z = data.tileZ();
            if (!overviewTiles.get(code)) {
                if (overview == null) overview = blank((meta.imageWidth() + stride - 1) / stride,
                        (meta.imageHeight() + stride - 1) / stride, MISSING);
                uploadPatch(overview, data, x * TILE / stride, z * TILE / stride, stride);
                overviewTiles.set(code);
            }
            if (!detail || hasDetail(x, z, code)) return;
            int px = x / PAGE_TILES, pz = z / PAGE_TILES;
            int key = pz * 64 + px;
            Page page = pages.get(key);
            if (page == null) {
                for (Base base : BASES.values()) releasedPages += base.trim(base == this);
                if (pages.size() >= MAX_PAGES) {
                    var it = pages.values().iterator();
                    it.next().texture.release();
                    it.remove();
                }
                page = new Page(blank(Math.min(PAGE, meta.imageWidth() - px * PAGE),
                        Math.min(PAGE, meta.imageHeight() - pz * PAGE), 0), new BitSet(PAGE_TILES * PAGE_TILES));
                pages.put(key, page);
            }
            uploadPatch(page.texture, data, x * TILE % PAGE, z * TILE % PAGE, 1);
            page.tiles.set(localTile(x, z));
        }

        private static MapBaseTexture blank(int w, int h, int color) {
            try (NativeImage image = new NativeImage(NativeImage.Format.RGBA, w, h, true)) {
                if (color != 0) image.fillRect(0, 0, w, h, color);
                return new MapBaseTexture(image);
            }
        }

        private static void uploadPatch(MapBaseTexture texture, MapTileResponsePayload data,
                                        int dx, int dz, int stride) {
            int w = (data.width() + stride - 1) / stride;
            int h = (data.height() + stride - 1) / stride;
            try (NativeImage image = new NativeImage(NativeImage.Format.RGBA, w, h, false)) {
                for (int y = 0; y < h; y++) {
                    int offset = Math.min(data.height() - 1, y * stride + stride / 2) * data.width();
                    for (int x = 0; x < w; x++) {
                        image.setPixelRGBA(x, y, MapBaseTexture.argbToRgba(
                                data.colors()[offset + Math.min(data.width() - 1, x * stride + stride / 2)]));
                    }
                }
                texture.upload(image, dx, dz);
            }
        }

        int trim(boolean keepView) {
            int count = 0;
            for (Iterator<Map.Entry<Integer, Page>> it = pages.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                int x = (entry.getKey() % 64) * PAGE_TILES, z = (entry.getKey() / 64) * PAGE_TILES;
                if (!keepView || x >= nearRight || z >= nearBottom
                        || x + PAGE_TILES <= nearLeft || z + PAGE_TILES <= nearTop) {
                    entry.getValue().texture.release();
                    it.remove();
                    count++;
                }
            }
            return count;
        }

        void close() {
            trim(false);
            if (overview != null) overview.release();
        }
    }

    public record Meta(int originX, int originZ, int step, int imageWidth, int imageHeight, int tileSize) {
        int cols() { return (imageWidth + TILE - 1) / TILE; }
        int rows() { return (imageHeight + TILE - 1) / TILE; }
    }
}
