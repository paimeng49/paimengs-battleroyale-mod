package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.command.CommandRoots;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.network.MatchBeaconSync;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;

import java.util.List;

public final class MatchBeaconScreen extends Screen {
    private static final String KEY = "gui.battleroyale.match_beacon.";
    private MatchBeaconSync.Snapshot snapshot;
    private boolean showRooms;
    private int page;

    private MatchBeaconScreen(MatchBeaconSync.Snapshot snapshot) {
        super(text("title"));
        this.snapshot = snapshot;
        showRooms = snapshot.rooms().stream().anyMatch(MatchBeaconSync.Row::available) || snapshot.maps().isEmpty();
    }

    public static void register() {
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (!level.isClientSide || !level.getBlockState(hit.getBlockPos()).is(ModItems.MATCH_BEACON_BLOCK)
                    || !ClientPlayNetworking.canSend(MatchBeaconSync.OPEN)) return InteractionResult.PASS;
            var request = PacketByteBufs.create();
            request.writeBlockPos(hit.getBlockPos());
            ClientPlayNetworking.send(MatchBeaconSync.OPEN, request);
            return InteractionResult.FAIL; // 已发送独立请求，不再放置手中物品或发送原版交互。
        });
        ClientPlayNetworking.registerGlobalReceiver(MatchBeaconSync.LIST, (client, handler, buf, sender) -> {
            MatchBeaconSync.Snapshot list;
            try { list = MatchBeaconSync.read(buf); }
            catch (RuntimeException ignored) { return; }
            client.execute(() -> {
                if (client.getConnection() != handler || client.player == null) return;
                if (list.open()) client.setScreen(new MatchBeaconScreen(list));
                else if (client.screen instanceof MatchBeaconScreen screen) {
                    screen.snapshot = list;
                    screen.rebuildWidgets();
                }
            });
        });
    }

    private static Component text(String key, Object... args) { return Component.translatable(KEY + key, args); }
    private List<MatchBeaconSync.Row> rows() { return showRooms ? snapshot.rooms() : snapshot.maps(); }

    @Override protected void init() {
        int center = width / 2;
        int w = Math.min(width - 16, 500);
        int perPage = Math.max(1, (height - 114) / 23);
        var entries = rows();
        page = Math.min(page, Math.max(0, (entries.size() - 1) / perPage));
        addRenderableWidget(Button.builder(text("rooms"), b -> select(true)).bounds(center - 94, 29, 90, 20).build()).active = !showRooms;
        addRenderableWidget(Button.builder(text("maps"), b -> select(false)).bounds(center + 4, 29, 90, 20).build()).active = showRooms;
        for (int i = page * perPage; i < Math.min(entries.size(), (page + 1) * perPage); i++) {
            var row = entries.get(i);
            var mode = switch (row.mode()) {
                case "classic", "frozen", "tdm", "assault" -> text("mode." + row.mode());
                default -> Component.literal(row.modeName());
            };
            String name = row.mapName().isBlank() ? row.id() : row.mapName();
            Component details = showRooms
                    ? text("room_row", row.id(), name, mode, text("phase." + row.phase()), row.players(), row.capacity())
                    : text("map_row", row.id(), name, mode);
            Component label = text(row.available() ? "join_row" : "disabled_row", details);
            var button = Button.builder(Component.literal(font.plainSubstrByWidth(label.getString(), w - 12)), b -> {
                if (minecraft != null && minecraft.getConnection() != null) {
                    minecraft.getConnection().sendCommand(CommandRoots.BR_PREFIX.substring(1)
                            + (showRooms ? " joinroom " : " join ") + row.id());
                }
                onClose();
            }).bounds(center - w / 2, 76 + (i % perPage) * 23, w, 20).build();
            button.active = row.available();
            button.setTooltip(Tooltip.create(row.available() ? details :
                    details.copy().append("\n").append(Component.literal(row.reason()))));
            addRenderableWidget(button);
        }
        int y = height - 28;
        addRenderableWidget(Button.builder(text("previous"), b -> { page--; rebuildWidgets(); })
                .bounds(center - 142, y, 68, 20).build()).active = page > 0;
        addRenderableWidget(Button.builder(text("next"), b -> { page++; rebuildWidgets(); })
                .bounds(center - 70, y, 68, 20).build()).active = (page + 1) * perPage < entries.size();
        addRenderableWidget(Button.builder(text("refresh"), b -> ClientPlayNetworking.send(MatchBeaconSync.REFRESH, PacketByteBufs.create()))
                .bounds(center + 2, y, 68, 20).build());
        addRenderableWidget(Button.builder(text("close"), b -> onClose())
                .bounds(center + 74, y, 68, 20).build());
    }

    private void select(boolean rooms) {
        showRooms = rooms;
        page = 0;
        rebuildWidgets();
    }

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);
        graphics.drawCenteredString(font, title, width / 2, 12, 0xffffff);
        String status = !snapshot.leader() ? "leader_only" : rows().stream().noneMatch(MatchBeaconSync.Row::available)
                ? (showRooms ? "no_rooms" : "no_maps") : null;
        if (status != null) graphics.drawCenteredString(font, text(status), width / 2, 58, 0xdddddd);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override public boolean isPauseScreen() { return false; }
}
