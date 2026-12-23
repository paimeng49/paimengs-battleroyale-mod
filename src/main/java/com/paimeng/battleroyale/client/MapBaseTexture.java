package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;

/** 只持有 GPU 纹理；上传所用的 NativeImage 由调用方立即释放。 */
final class MapBaseTexture extends AbstractTexture {
    private static long nextId;
    final ResourceLocation location = new ResourceLocation("battleroyale", "map_cache/" + nextId++);
    final int width;
    final int height;

    MapBaseTexture(NativeImage image) {
        width = image.getWidth();
        height = image.getHeight();
        try {
            TextureUtil.prepareImage(getId(), width, height);
            upload(image, 0, 0);
            manager().register(location, this);
        } catch (RuntimeException e) {
            releaseId();
            throw e;
        }
    }

    void upload(NativeImage image, int x, int y) {
        bind();
        image.upload(0, x, y, false);
    }

    long bytes() {
        return (long) width * height * 4;
    }

    void release() {
        manager().release(location);
    }

    // 动态纹理在资源重载时继续使用现有 GL 对象，不需要保留 CPU 副本。
    @Override
    public void load(ResourceManager resources) {
    }

    @Override
    public void close() {
        releaseId();
    }

    private static TextureManager manager() {
        return Minecraft.getInstance().getTextureManager();
    }

    /** 服务端为 RGB/ARGB；NativeImage 在小端平台要 ABGR 整数（内存字节 RGBA）。 */
    static int argbToRgba(int color) {
        int alpha = color & 0xFF000000;
        if (alpha == 0) alpha = 0xFF000000;
        return alpha | ((color & 0xFF) << 16) | (color & 0xFF00) | ((color >>> 16) & 0xFF);
    }
}
