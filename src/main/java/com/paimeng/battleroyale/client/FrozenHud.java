package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.paimeng.battleroyale.game.FrozenMode;
import com.paimeng.battleroyale.map.GameWorldManager;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import java.util.Locale;

public final class FrozenHud {
    public static boolean snowing(ClientLevel world) {
        return world != null && level == world && storm;
    }

    private static void setWeather(ClientLevel world, boolean snow) {
        world.getLevelData().setRaining(snow);
        world.setRainLevel(snow ? 1f : 0f);
        world.setThunderLevel(0f);
    }
    private static final ResourceLocation FROST = new ResourceLocation("minecraft", "textures/misc/powder_snow_outline.png");
    private static ClientLevel level;
    private static boolean storm;
    private static long deadline, received, wind;
    private static int lastSecond;
    private static String label, temperature;
    private static int tempColor;

    static void register() {
        ClientPlayNetworking.registerGlobalReceiver(FrozenMode.SYNC, (client, handler, buf, reply) -> {
            var dimension = buf.readResourceLocation();
            boolean snow = buf.readBoolean();
            int seconds = buf.readInt();
            float value = buf.readFloat();
            client.execute(() -> {
                if (client.level == null || !GameWorldManager.isGameWorld(client.level.dimension())
                        || !client.level.dimension().location().equals(dimension)) return;
                setWeather(client.level, seconds != -2 && snow);
                if (seconds == -2) { level = null; return; }
                long now = client.level.getGameTime();
                long target = seconds < 0 ? -1 : now + seconds * 20L;
                // 小于五刻的网络抖动不移动截止时刻，跨阶段及明显偏差立即校准。
                if (level != client.level || snow != storm || Math.abs(target - deadline) >= 5 || seconds < 0) {
                    deadline = target;
                    lastSecond = Integer.MIN_VALUE;
                    if (!storm || level != client.level) wind = now;
                }
                level = client.level;
                received = now;
                storm = snow;
                // 存活体温夹在 10.0 ~ 36.5：HUD 最低只显 10.0℃，触底附加"严重失温！"警告。
                temperature = value < 0 ? null : value <= 10f
                        ? String.format(Locale.ROOT, "体温: %.1f℃ 严重失温！", Math.max(10f, value))
                        : String.format(Locale.ROOT, "体温: %.1f℃", value);
                tempColor = value < 30 ? 0xFFFF5858 : 0xFFBCEDFF;
            });
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (level == null) return;
            if (client.level != level) { level = null; return; }
            if (level.getGameTime() - received > 100) { setWeather(level, false); level = null; return; }
            // 主世界的全服天气广播不能覆盖当前比赛的降雪。
            setWeather(level, storm);
            var p = client.player;
            if (!storm || client.isPaused() || p == null) return;
            var random = level.random;
            for (int i = 0; i < 9; i++) {
                double x = p.getX() + random.nextDouble()*16-8, z = p.getZ() + random.nextDouble()*16-8;
                double y = p.getY() + random.nextDouble()*7;
                if (level.canSeeSky(net.minecraft.core.BlockPos.containing(x,y,z)))
                    level.addParticle(ParticleTypes.SNOWFLAKE, x,y,z, .13,-.1,.04);
            }
            if (level.getGameTime() >= wind) {
                wind = level.getGameTime()+80;
                level.playLocalSound(p.getX(),p.getY(),p.getZ(),SoundEvents.ELYTRA_FLYING,SoundSource.WEATHER,.35f,.65f,false);
            }
        });
        HudRenderCallback.EVENT.register(FrozenHud::render);
        net.fabricmc.fabric.api.client.rendering.v1.BlockEntityRendererRegistry.register(
                com.paimeng.battleroyale.game.FuelCampfire.TIMER, context ->
                (timer, partial, pose, buffers, light, overlay) -> {
                    Minecraft mc = Minecraft.getInstance();
                    int seconds = timer.seconds();
                    if (seconds <= 0 || mc.player == null) return;
                    var pos = timer.getBlockPos();
                    if (timer.cooking()) {
                        pose.pushPose();
                        pose.translate(.5, 1.035, .5);
                        pose.mulPose(com.mojang.math.Axis.XP.rotationDegrees(90));
                        pose.scale(.78f, .78f, .78f);
                        mc.getItemRenderer().renderStatic(net.minecraft.world.item.Items.PORKCHOP.getDefaultInstance(),
                                net.minecraft.world.item.ItemDisplayContext.FIXED, light, overlay, pose, buffers, mc.level, 0);
                        pose.popPose();
                    }
                    if (mc.options.hideGui) return;
                    boolean aimed = mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit
                            && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && pos.equals(hit.getBlockPos());
                    if (!aimed && pos.distToCenterSqr(mc.player.position()) > 64) return;
                    String text = "火焰剩余时间: " + seconds + "秒"
                            + (timer.cooking() ? "  ·  烤肉: " + timer.cookingSeconds() + "秒" : "");
                    pose.pushPose();
                    pose.translate(.5, 1.5, .5);
                    pose.mulPose(mc.gameRenderer.getMainCamera().rotation());
                    pose.scale(-.022f, -.022f, .022f);
                    mc.font.drawInBatch(text, -mc.font.width(text) / 2f, -4, 0xFFFF4444, false,
                            pose.last().pose(), buffers, net.minecraft.client.gui.Font.DisplayMode.NORMAL,
                            0x88000000, net.minecraft.client.renderer.LightTexture.FULL_BRIGHT);
                    pose.popPose();
                });
    }

    private static void render(GuiGraphics g, float partial) {
        Minecraft client = Minecraft.getInstance();
        if (level == null || client.level != level || client.options.hideGui || client.player == null
                || ClientStatsState.isTdm()) return;
        int w = g.guiWidth(), h = g.guiHeight();
        if (storm) {
            RenderSystem.enableBlend();
            g.setColor(1,1,1,.42f);
            g.blit(FROST, 0,0,0,0,w,h,w,h);
            g.setColor(1,1,1,1);
            RenderSystem.disableBlend();
        }
        int seconds = deadline < 0 ? -1 : (int)Math.max(0, (deadline-level.getGameTime()+19)/20);
        if (lastSecond != seconds) {
            lastSecond = seconds;
            label = seconds < 0 ? "[晴天] 风暴已结束" : (storm ? "[暴风雪] 剩余时间: " : "[晴天] 倒计时: ")
                    + String.format(Locale.ROOT,"%02d:%02d", seconds/60,seconds%60);
        }
        int x = w - 11 - client.font.width(label), y = 128;
        int color = storm ? 0xFFFF6262 : 0xFFC3F2FF;
        g.fill(x-6,y-4,w-7,y+12,0xD0121D2B);
        g.fill(x-6,y-4,x-4,y+12,color);
        g.drawString(client.font,label,x,y,color);
        if (temperature != null) {
            int tx = w/2-91, ty = h-61;
            g.fill(tx-3,ty-2,tx+client.font.width(temperature)+3,ty+10,0xAD101925);
            g.drawString(client.font,temperature,tx,ty,tempColor);
        }
    }
}
