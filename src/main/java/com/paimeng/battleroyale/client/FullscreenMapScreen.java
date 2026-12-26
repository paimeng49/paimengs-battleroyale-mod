package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.BattleRoyaleMod;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.network.chat.Component;

/**
 * 按 M 打开的全屏地图。
 *
 * <p>地图区域 = 屏幕宽 60% × 高 65%，水平居中，顶部留 10%、底部留 25% 完全透明；
 * 区域之外不铺任何半透明黑底，能直接看到游戏画面。
 *
 * <p>C3-1 起：底图数据来自 C2 的 {@link ClientMapCache}（服务端 64x64 Tile 切片），
 * 不再读旧的 {@code MapThumbnailGenerator}。本阶段只画底图 + 玩家箭头，
 * 不画毒圈、标点、物资点名字、队友。
 */
public final class FullscreenMapScreen extends Screen {
    /** 地图区域占屏幕宽 / 高的比例（与需求一致，勿随意改动）。 */
    private static final double REGION_WIDTH_RATIO = 0.60;
    private static final double REGION_HEIGHT_RATIO = 0.65;
    private static final double REGION_TOP_RATIO = 0.10;
    private double panX;
    private double panY;
    private double zoom = 1.0;
    private boolean zoomPending;
    private boolean dragging;
    private double lastMouseX;
    private double lastMouseY;
    // [BR-MAP-PING] 左键"点击 vs 拖拽"判定：按下位置与时间，松手时没移动多远
    // 且没拖太久就当作一次普通标点（点地图 = WAYPOINT，敌人标点仍只能 V 键双击）。
    private double pressX;
    private double pressY;
    private long pressAtMs;
    private boolean dragMoved;

    /** 点击判定阈值：位移 ≤3 屏幕像素且时长 ≤300ms 视为一次点击标点。 */
    private static final double CLICK_MAX_MOVE = 3.0;
    private static final long CLICK_MAX_HOLD_MS = 300L;

    public FullscreenMapScreen() {
        super(Component.literal("全屏地图"));
        // 全屏地图只读取 C2 已收到的 Tile 缓存，不在打开界面时触发重建。
    }

    @Override
    protected void init() {
        panX = 0;
        panY = 0;
        if (MapRenderer.hasBaseMap()) {
            zoom = fitZoom();
            zoomPending = false;
        } else {
            // 底图元数据还没到（第一个 Tile 在路上）：等 render 里第一次就绪时再适配。
            zoom = 1.0;
            zoomPending = true;
        }
        BattleRoyaleMod.LOGGER.info("[BR-MAP-C3] 打开全屏地图：底图就绪={}，缓存 Tile 数={}",
                MapRenderer.hasBaseMap(), ClientMapCache.size());
    }

    /** 保持底图宽高比：缩放后整幅图必须装进 60% × 65% 的区域，不足部分由区域底色填充。 */
    private double fitZoom() {
        int[] region = regionBounds();
        return MapRenderer.fitZoom(region[2] - region[0], region[3] - region[1]);
    }

    private final int[] region = new int[4];
    private static final Component LOADING = Component.literal("地图数据加载中…");

    /** 地图区域四边；渲染及输入都复用同一个小数组。 */
    private int[] regionBounds() {
        int regionLeft = (int) Math.round(width * (1.0 - REGION_WIDTH_RATIO) / 2.0);
        int regionRight = width - regionLeft;
        int regionTop = (int) Math.round(height * REGION_TOP_RATIO);
        int regionBottom = (int) Math.round(regionTop + height * REGION_HEIGHT_RATIO);
        region[0] = regionLeft;
        region[1] = regionTop;
        region[2] = regionRight;
        region[3] = regionBottom;
        return region;
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        PoseStack matrices = graphics.pose();
        if (zoomPending && MapRenderer.hasBaseMap()) {
            zoom = fitZoom();
            zoomPending = false;
        }
        int[] region = regionBounds();
        int regionLeft = region[0];
        int regionTop = region[1];
        int regionRight = region[2];
        int regionBottom = region[3];
        // 只给地图区域铺深色底；外围完全透明。
        GuiDraw.fill(matrices, regionLeft, regionTop, regionRight, regionBottom, 0xCC1A1A1A);
        if (MapRenderer.hasBaseMap()) {
            matrices.pushPose();
            try {
                // 底图 + 玩家白色箭头（方向换算统一在 MapRenderer 里，沿用旧公式）。
                MapRenderer.renderFullscreenMap(graphics, minecraft.player,
                        regionLeft, regionTop, regionRight, regionBottom, zoom, panX, panY);
            } finally {
                matrices.popPose();
            }
        } else if (minecraft.player != null) {
            GuiDraw.drawCenteredText(matrices, font, LOADING,
                    (regionLeft + regionRight) / 2, (regionTop + regionBottom) / 2, 0xFFCCCCCC);
        }
        super.render(graphics, mouseX, mouseY, delta);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_M || keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE) {
            minecraft.setScreen(null);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            dragging = true;
            dragMoved = false;
            pressX = mouseX;
            pressY = mouseY;
            pressAtMs = System.currentTimeMillis();
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == 0) {
            dragging = false;
            // [BR-MAP-PING] 左键点击（没拖拽）：屏幕坐标逆算世界坐标，发普通标点。
            // 拖拽平移与点击互不干扰——按住拖动过 3 像素以上就只平移不标点。
            boolean click = !dragMoved
                    && Math.hypot(mouseX - pressX, mouseY - pressY) <= CLICK_MAX_MOVE
                    && System.currentTimeMillis() - pressAtMs <= CLICK_MAX_HOLD_MS;
            dragMoved = false;
            if (click && MapRenderer.hasBaseMap()) {
                int[] region = regionBounds();
                if (mouseX >= region[0] && mouseX < region[2]
                        && mouseY >= region[1] && mouseY < region[3]) {
                    double[] world = MapRenderer.fullscreenScreenToWorld(
                            mouseX, mouseY, region[0], region[1], region[2], region[3],
                            zoom, panX, panY);
                    if (world != null) {
                        MapPingClient.sendAt(minecraft, world[0], world[1]);
                    }
                }
            }
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (dragging && button == 0) {
            if (Math.hypot(mouseX - pressX, mouseY - pressY) > CLICK_MAX_MOVE) {
                dragMoved = true;
            }
            panX += mouseX - lastMouseX;
            panY += mouseY - lastMouseY;
            lastMouseX = mouseX;
            lastMouseY = mouseY;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        double old = zoom;
        zoom = Math.max(0.02, Math.min(8.0, zoom * (1.0 + amount * 0.1)));
        int[] region = regionBounds();
        double centerX = (region[0] + region[2]) / 2.0;
        double centerY = (region[1] + region[3]) / 2.0;
        // panX/panY 是缩放前的屏幕平移量；用地图区域中心而不是整个屏幕中心，
        // 鼠标下的地图像素才能在滚轮缩放后保持原位。
        panX += (mouseX - centerX - panX) * (1.0 - zoom / old);
        panY += (mouseY - centerY - panY) * (1.0 - zoom / old);
        return true;
    }
}
