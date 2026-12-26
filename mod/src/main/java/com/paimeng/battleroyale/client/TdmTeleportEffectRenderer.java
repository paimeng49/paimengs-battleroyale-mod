package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.paimeng.battleroyale.game.mode.TdmTeleportEffects;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

/** 轻量几何动画：红队八芒焰星，蓝队双三角冰星。 */
final class TdmTeleportEffectRenderer {
    private static final double TAU = Math.PI * 2;
    private static final List<Effect> ACTIVE = new ArrayList<>();
    private static final MultiBufferSource.BufferSource BUFFERS = MultiBufferSource.immediate(new BufferBuilder(4096));
    private static ClientLevel world;
    private record Effect(int kind, Vec3 pos, long start) {}

    private TdmTeleportEffectRenderer() {}

    static void register() {
        ClientPlayNetworking.registerGlobalReceiver(TdmTeleportEffects.CHANNEL, (client, handler, buf, sender) -> {
            var dimension = buf.readResourceLocation();
            int kind = buf.readUnsignedByte();
            if (kind > 4 || buf.readableBytes() != (kind == 0 ? 0 : 24)) return;
            Vec3 pos = kind == 0 ? Vec3.ZERO : new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble());
            client.execute(() -> {
                if (client.getConnection() != handler || client.level == null
                        || !dimension.equals(client.level.dimension().location())) return;
                updateWorld(client.level);
                if (kind == 0) ACTIVE.clear();
                else if (ACTIVE.size() < TdmTeleportEffects.MAX_ACTIVE) {
                    ACTIVE.add(new Effect(kind, pos, world.getGameTime()));
                }
            });
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            updateWorld(client.level);
            if (world != null) ACTIVE.removeIf(effect -> world.getGameTime() - effect.start >= TdmTeleportEffects.duration(effect.kind));
        });
        WorldRenderEvents.AFTER_TRANSLUCENT.register(TdmTeleportEffectRenderer::render);
    }

    private static void updateWorld(ClientLevel level) {
        if (world != level) {
            ACTIVE.clear();
            world = level;
        }
    }

    private static void render(WorldRenderContext context) {
        if (world != context.world() || ACTIVE.isEmpty() || context.matrixStack() == null) return;
        var stack = context.matrixStack();
        var layer = RenderType.debugQuads();
        var vertices = BUFFERS.getBuffer(layer);
        Vec3 camera = context.camera().getPosition();
        for (Effect effect : ACTIVE) {
            if (effect.pos.distanceToSqr(camera) > TdmTeleportEffects.RANGE * TdmTeleportEffects.RANGE) continue;
            double t = (world.getGameTime() - effect.start + context.tickDelta()) / TdmTeleportEffects.duration(effect.kind);
            if (t < 0 || t >= 1) continue;
            stack.pushPose();
            stack.translate(effect.pos.x - camera.x, effect.pos.y - camera.y + 0.025, effect.pos.z - camera.z);
            draw(vertices, stack.last().pose(), effect.kind, t);
            stack.popPose();
        }
        BUFFERS.endBatch(layer);
    }

    private static void draw(VertexConsumer out, Matrix4f pose, int kind, double t) {
        boolean red = (kind & 1) == 1;
        boolean respawn = kind >= 3;
        int main = red ? 0xff3025 : 0x278bff;
        int light = red ? 0xffb65a : 0x67edff;
        double ease = 1 - (1 - t) * (1 - t);
        double radius = respawn ? 0.35 + 1.65 * ease : 1.75 * (1 - ease) + 0.20;
        double opacity = Math.min(1, t * 18) * Math.min(1, (1 - t) * (respawn ? 3.4 : 2.5));
        double spin = (respawn ? 0.55 : -0.55) * t;
        for (int i = 0; i < 32; i++) {
            double a = spin + TAU * i / 32;
            double b = spin + TAU * (i + 1) / 32;
            strip(out, pose, radius, a, radius, b, 0.045, main, (int) (224 * opacity));
            strip(out, pose, radius * 0.69, a, radius * 0.69, b, 0.024, light, (int) (171 * opacity));
            if (i % 2 == 0) strip(out, pose, radius * 0.80, a, radius * 0.91, a, 0.023, light, (int) (210 * opacity));
        }
        int corners = red ? 4 : 3;
        for (int ring = 0; ring < 2; ring++) {
            for (int i = 0; i < corners; i++) {
                double a = spin + TAU * (i + ring * 0.5) / corners;
                strip(out, pose, radius * 0.65, a, radius * 0.65, a + TAU / corners,
                        0.026, light, (int) (220 * opacity));
            }
        }
        double height = respawn ? 3.9 * Math.min(1, ease * 1.5) : 3.1 * (1 - 0.55 * ease);
        double beamRadius = radius * 0.27;
        for (int i = 0; i < 8; i++) {
            double a = spin + TAU * i / 8;
            double b = a + TAU / 8;
            beam(out, pose, beamRadius, a, b, height, main, (int) (112 * opacity));
            beam(out, pose, beamRadius * 0.37, a, b, height * 0.78, light, (int) (85 * opacity));
        }
    }

    private static void strip(VertexConsumer out, Matrix4f pose, double r0, double a, double r1, double b,
                              double width, int color, int alpha) {
        double x0 = r0 * Math.cos(a), z0 = r0 * Math.sin(a);
        double x1 = r1 * Math.cos(b), z1 = r1 * Math.sin(b);
        double scale = width / Math.hypot(x1 - x0, z1 - z0);
        double dx = (z1 - z0) * scale, dz = (x0 - x1) * scale;
        vertex(out, pose, x0 - dx, 0, z0 - dz, color, alpha);
        vertex(out, pose, x0 + dx, 0, z0 + dz, color, alpha);
        vertex(out, pose, x1 + dx, 0, z1 + dz, color, alpha);
        vertex(out, pose, x1 - dx, 0, z1 - dz, color, alpha);
    }

    private static void beam(VertexConsumer out, Matrix4f pose, double r, double a, double b,
                             double height, int color, int alpha) {
        double x0 = r * Math.cos(a), z0 = r * Math.sin(a);
        double x1 = r * Math.cos(b), z1 = r * Math.sin(b);
        vertex(out, pose, x0, 0, z0, color, alpha);
        vertex(out, pose, x1, 0, z1, color, alpha);
        vertex(out, pose, x1, height, z1, color, 0);
        vertex(out, pose, x0, height, z0, color, 0);
    }

    private static void vertex(VertexConsumer out, Matrix4f pose, double x, double y, double z, int color, int alpha) {
        out.vertex(pose, (float) x, (float) y, (float) z)
                .color((color >> 16) & 255, (color >> 8) & 255, color & 255, alpha).endVertex();
    }
}
