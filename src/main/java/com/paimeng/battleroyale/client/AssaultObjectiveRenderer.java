package com.paimeng.battleroyale.client;

import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.paimeng.battleroyale.game.mode.AssaultObjective;
import com.paimeng.battleroyale.network.MapEditorSyncPayload;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.AABB;

final class AssaultObjectiveRenderer {
    private static final MultiBufferSource.BufferSource BUFFERS = MultiBufferSource.immediate(new BufferBuilder(256));
    private static ClientLevel world;
    private static AABB bounds;
    private static boolean attack, inside;
    private static int color;

    static void register() {
        ClientPlayNetworking.registerGlobalReceiver(AssaultObjective.CHANNEL, (client, handler, buf, sender) -> {
            var dimension = buf.readResourceLocation();
            var area = MapEditorSyncPayload.readObjective(buf);
            int side = buf.readUnsignedByte();
            client.execute(() -> {
                if (client.getConnection() != handler || client.level == null || !client.level.dimension().location().equals(dimension)) return;
                world = client.level;
                attack = side == 1;
                color = attack ? 0xffbcff36 : 0xffff4242;
                if (!attack || area == null) inside = false;
                bounds = area == null ? null : area.bounds();
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clear());
        ClientTickEvents.END_CLIENT_TICK.register(client -> tick(client));
        HudRenderCallback.EVENT.register((g, delta) -> guide(g));
        WorldRenderEvents.AFTER_TRANSLUCENT.register(AssaultObjectiveRenderer::render);
    }

    private static void clear() { world = null; bounds = null; inside = false; }

    private static void render(WorldRenderContext context) {
        if (world != context.world() || bounds == null || context.matrixStack() == null) return;
        var camera = context.camera().getPosition();
        double dx = Math.max(0, Math.max(bounds.minX - camera.x, camera.x - bounds.maxX));
        double dy = Math.max(0, Math.max(bounds.minY - camera.y, camera.y - bounds.maxY));
        double dz = Math.max(0, Math.max(bounds.minZ - camera.z, camera.z - bounds.maxZ));
        if (dx*dx + dy*dy + dz*dz > AssaultObjective.RENDER_RANGE * AssaultObjective.RENDER_RANGE) return;
        wall(context, bounds.move(-camera.x, -camera.y, -camera.z));
        var layer = RenderType.lines();
        LevelRenderer.renderLineBox(context.matrixStack(), BUFFERS.getBuffer(layer),
                bounds.move(-camera.x, -camera.y, -camera.z), 1f, attack ? 1f : .2f, .15f, .95f);
        BUFFERS.endBatch(layer);
    }

    private static void wall(WorldRenderContext context, AABB box) {
        ZoneWallRenderer.ensureWhiteTextureLoaded();
        var layer = ZoneWallRenderer.ZONE_WALL;
        var out = BUFFERS.getBuffer(layer);
        var matrix = context.matrixStack().last().pose();
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            for (int k = 0; k < 8; k++) {
                int n = k < 4 ? k : 7-k;
                int corner = n < 2 ? i : j;
                float x = (float)(corner == 0 || corner == 3 ? box.minX : box.maxX);
                float z = (float)(corner < 2 ? box.minZ : box.maxZ);
                float y = (float)(n == 0 || n == 3 ? box.maxY : box.minY);
                out.vertex(matrix,x,y,z).color(color >> 16 & 255,color >> 8 & 255,color & 255,68)
                        .uv(0,0).uv2(15728880).normal(0,1,0).endVertex();
            }
        }
        BUFFERS.endBatch(layer);
    }

    private static void tick(Minecraft c) {
        if (world != c.level) { clear(); return; }
        var p = c.player;
        if (bounds == null || p == null || c.isPaused()) return;
        boolean now = attack && bounds.contains(p.position());
        if (now != inside) {
            inside = now;
            p.displayClientMessage(Component.translatable(now ? "br.objective.enter" : "br.objective.exit"), true);
            if (now) p.playSound(net.minecraft.sounds.SoundEvents.EXPERIENCE_ORB_PICKUP, 1, 1);
        }
        var m = bounds.getCenter();
        if (p.tickCount % 5 == 0 && p.distanceToSqr(m) <= 4096) {
            world.addParticle(new net.minecraft.core.particles.DustParticleOptions(
                    new org.joml.Vector3f(1, attack ? 1 : .15f, .1f), 1.6f), m.x, m.y, m.z, 0,.08,0);
        }
    }

    private static void guide(net.minecraft.client.gui.GuiGraphics g) {
        var c = Minecraft.getInstance();
        var p = c.player;
        if (!attack || bounds == null || world != c.level || p == null) return;
        var d = bounds.getCenter().subtract(p.position());
        double angle = Math.atan2(-d.x,d.z) - Math.toRadians(p.getYRot());
        int index = Math.floorMod((int)Math.round(angle * 4 / Math.PI),8);
        GuiDraw.drawCenteredText(g.pose(), c.font, Component.translatable("br.objective.distance",
                "↑↗→↘↓↙←↖".substring(index,index+1), Math.round(d.length())), g.guiWidth()/2, 24, color);
    }

    static void map(net.minecraft.client.gui.GuiGraphics g, ClientMapCache.Meta meta, double zoom) {
        var c = Minecraft.getInstance();
        if (bounds == null || world != c.level) return;
        double step = meta.step();
        var pose = g.pose();
        pose.pushPose();
        try {
            pose.translate((bounds.getCenter().x - meta.originX()) / step,
                    (bounds.getCenter().z - meta.originZ()) / step, 0);
            pose.scale((float) (1 / zoom), (float) (1 / zoom), 1);
            int x = (int) Math.ceil(bounds.getXsize() * zoom / step / 2);
            int z = (int) Math.ceil(bounds.getZsize() * zoom / step / 2);
            // 与地图其他图层使用相同的直绘路径，不在地图裁剪期间刷出共享 GUI 批次。
            GuiDraw.fill(pose, -x, -z, x, z, (color & 0xffffff) | 0x44000000);
            GuiDraw.fill(pose, -x, -z, x, -z + 1, color);
            GuiDraw.fill(pose, -x, z - 1, x, z, color);
            GuiDraw.fill(pose, -x, -z, -x + 1, z, color);
            GuiDraw.fill(pose, x - 1, -z, x, z, color);
            GuiDraw.fill(pose, -2, -2, 3, 3, color);
            GuiDraw.drawCenteredText(pose, c.font, Component.translatable("br.objective"), 0, -12, color);
        } finally {
            pose.popPose();
        }
    }
    private AssaultObjectiveRenderer() {}
}
