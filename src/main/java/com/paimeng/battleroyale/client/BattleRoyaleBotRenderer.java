package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.paimeng.battleroyale.entity.BattleRoyaleBot;
import net.minecraft.client.model.*;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.*;
import net.minecraft.client.renderer.entity.layers.*;
import net.minecraft.resources.ResourceLocation;

public final class BattleRoyaleBotRenderer extends LivingEntityRenderer<BattleRoyaleBot, PlayerModel<BattleRoyaleBot>> {
    private static final ResourceLocation STEVE = new ResourceLocation("minecraft", "textures/entity/player/wide/steve.png");
    private static final ResourceLocation ALEX = new ResourceLocation("minecraft", "textures/entity/player/slim/alex.png");
    private final PlayerModel<BattleRoyaleBot> wide, slim;

    public BattleRoyaleBotRenderer(EntityRendererProvider.Context ctx) {
        super(ctx, new PlayerModel<>(ctx.bakeLayer(ModelLayers.PLAYER), false), .5f);
        wide = model;
        slim = new PlayerModel<>(ctx.bakeLayer(ModelLayers.PLAYER_SLIM), true);
        addLayer(new HumanoidArmorLayer<>(this, new HumanoidModel<>(ctx.bakeLayer(ModelLayers.PLAYER_INNER_ARMOR)),
                new HumanoidModel<>(ctx.bakeLayer(ModelLayers.PLAYER_OUTER_ARMOR)), ctx.getModelManager()));
        addLayer(new ItemInHandLayer<>(this, ctx.getItemInHandRenderer()));
    }

    @Override public ResourceLocation getTextureLocation(BattleRoyaleBot bot) {
        return (bot.getUUID().getLeastSignificantBits() & 1) == 0 ? STEVE : ALEX;
    }
    @Override public void render(BattleRoyaleBot bot, float yaw, float partial, PoseStack poses, MultiBufferSource buffers, int light) {
        model = getTextureLocation(bot) == STEVE ? wide : slim;
        model.rightArmPose = bot.getMainHandItem().isEmpty() ? HumanoidModel.ArmPose.EMPTY : HumanoidModel.ArmPose.ITEM;
        super.render(bot, yaw, partial, poses, buffers, light);
    }
    @Override protected boolean shouldShowName(BattleRoyaleBot bot) { return bot.hasCustomName(); }
}
