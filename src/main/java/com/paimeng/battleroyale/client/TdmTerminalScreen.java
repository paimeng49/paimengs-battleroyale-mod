package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.network.TdmTerminalSync;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.ArrayList;
import java.util.List;

public final class TdmTerminalScreen extends Screen {
    private final long nonce;
    private final List<String> labels;
    private int page;
    private int perPage;

    private TdmTerminalScreen(long nonce, List<String> labels) {
        super(Component.literal("团队竞技武器自选终端 · 免费"));
        this.nonce = nonce;
        this.labels = labels;
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(TdmTerminalSync.OPEN, (client, handler, buf, sender) -> {
            long nonce = buf.readLong();
            int count = buf.readVarInt();
            if (count < 0 || count > 128) return;
            List<String> labels = new ArrayList<>();
            for (int i = 0; i < count; i++) labels.add(buf.readUtf(256));
            client.execute(() -> client.setScreen(new TdmTerminalScreen(nonce, labels)));
        });
    }

    @Override protected void init() {
        perPage = Math.max(1, (height - 75) / 24);
        page = Math.min(page, Math.max(0, (labels.size() - 1) / perPage));
        int w = Math.min(width - 16, 420);
        for (int i = page * perPage; i < Math.min(labels.size(), (page + 1) * perPage); i++) {
            int index = i;
            String text = labels.get(i);
            var button = Button.builder(Component.literal(font.plainSubstrByWidth(text, w - 12)), b -> {
                var buf = PacketByteBufs.create();
                buf.writeLong(nonce);
                buf.writeInt(index);
                ClientPlayNetworking.send(TdmTerminalSync.PICK, buf);
                onClose();
            }).bounds((width-w)/2, 32 + (i % perPage)*24, w, 20).build();
            button.setTooltip(net.minecraft.client.gui.components.Tooltip.create(Component.literal(text)));
            addRenderableWidget(button);
        }
        addRenderableWidget(Button.builder(Component.literal("上一页"), b -> { page--; rebuildWidgets(); })
                .bounds(width/2-84,height-29,78,20).build()).active = page > 0;
        addRenderableWidget(Button.builder(Component.literal("下一页"), b -> { page++; rebuildWidgets(); })
                .bounds(width/2+6,height-29,78,20).build()).active = (page+1)*perPage < labels.size();
    }

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);
        graphics.drawCenteredString(font, title, width/2, 12, 0xffffff);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override public boolean isPauseScreen() { return false; }
}
