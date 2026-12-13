package com.paimeng.battleroyale.client;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;

/**
 * [MED-R241 模块二] 打药进度条 HUD（类似吃鸡读条）：
 * 屏幕横中线、快捷栏正上方，一条居中的绿白进度条 + 物品名。
 *
 * <p>数据源 {@link ClientMedicationState}：服务端 med_state 包起 / 收条，
 * 进度本地按 tick 走；{@code tickDelta} 做帧间插值，条是平滑的。
 */
@Environment(EnvType.CLIENT)
public final class MedicationHudRenderer {

    /** 进度条尺寸与位置（快捷栏顶缘约在 height-39，条放在其上方一点）。 */
    private static final int BAR_WIDTH = 140;
    private static final int BAR_HEIGHT = 8;
    private static final int BAR_OFFSET_FROM_CENTER = 34;

    private static final int BACKDROP = 0xB0000000;   // 半透黑底
    private static final int FILL = 0xFF4CD964;       // 医疗绿
    private static final int FILL_EDGE = 0xFF9BFFB0;  // 走条前沿亮边
    private static final int TEXT = 0xFFFFFFFF;
    private static final int TEXT_SHADOW = 0xB0000000;

    private MedicationHudRenderer() {
    }

    /** 挂在 {@code HudRenderCallback.EVENT} 上，每帧一次。 */
    public static void render(GuiGraphics graphics, float tickDelta) {
        if (!ClientMedicationState.isActive()) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        LocalPlayer player = client.player;
        if (player == null || client.options.hideGui) {
            return;
        }
        Font text = client.font;
        float progress = ClientMedicationState.progress(tickDelta);

        int screenW = client.getWindow().getGuiScaledWidth();
        int screenH = client.getWindow().getGuiScaledHeight();
        int barX = (screenW - BAR_WIDTH) / 2;
        int barY = screenH / 2 + BAR_OFFSET_FROM_CENTER;

        // 底槽 + 进度填充
        graphics.fill(barX - 1, barY - 1, barX + BAR_WIDTH + 1, barY + BAR_HEIGHT + 1, BACKDROP);
        int filled = Math.round(BAR_WIDTH * progress);
        if (filled > 0) {
            graphics.fill(barX, barY, barX + filled, barY + BAR_HEIGHT, FILL);
            // 前沿 2px 亮边（接近走满时不越界）
            int edgeX = Math.max(barX, barX + filled - 2);
            graphics.fill(edgeX, barY, barX + filled, barY + BAR_HEIGHT, FILL_EDGE);
        }

        // 物品名（服务端 start 包带的显示名，已含翻译）：居中画在条上方
        var label = ClientMedicationState.label();
        if (label != null) {
            String name = label.getString();
            int textY = barY - text.lineHeight - 2;
            graphics.drawCenteredString(text, name, screenW / 2, textY + 1, TEXT_SHADOW);
            graphics.drawCenteredString(text, name, screenW / 2, textY, TEXT);
        }
    }
}
