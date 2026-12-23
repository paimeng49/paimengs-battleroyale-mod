package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.paimeng.battleroyale.entity.BombEntity;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.resources.ResourceLocation;

/**
 * [BR-REDZONE 模块四] 炸弹实体渲染器：加载烘焙好的 quad 模型（黑色卡通圆球 + 引信），
 * 下落时绕 Y 轴缓慢自转（与空投同款动画），引信朝上。
 */
public final class BombEntityRenderer extends EntityRenderer<BombEntity> {
    private static final RenderType LAYER = RenderType.entityCutoutNoCull(BombModel.TEXTURE);
    private final BombModel model;

    public BombEntityRenderer(EntityRendererProvider.Context context) {
        super(context);
        this.shadowRadius = 0.4F;
        this.model = BombModel.get();
    }

    @Override
    public void render(BombEntity entity, float yaw, float tickDelta, PoseStack pose,
                       MultiBufferSource buffers, int packedLight) {
        if (model.isEmpty()) {
            return;
        }
        pose.pushPose();
        // 球体底部贴实体脚底，让整弹落在包围盒中央。
        pose.translate(0.0D, -0.15D, 0.0D);
        pose.mulPose(com.mojang.math.Axis.YP.rotationDegrees((entity.tickCount + tickDelta) * 4.0F));
        VertexConsumer consumer = buffers.getBuffer(LAYER);
        model.draw(pose.last().pose(), pose.last().normal(), consumer, packedLight);
        pose.popPose();
    }

    @Override
    public ResourceLocation getTextureLocation(BombEntity entity) {
        return BombModel.TEXTURE;
    }
}
