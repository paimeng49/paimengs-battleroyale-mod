package com.paimeng.battleroyale.mixin;

import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * [MED-R242 模块二] 暴露原版 protected 字段 {@code LivingEntity.jumping}。
 *
 * <p>客户端的 {@code LocalPlayer.jumping} 每 tick 由输入（空格 / 跳跃键）写入，
 * 正是需求说的「检测到 player.jumping 为 true 立刻取消打药」的那个状态；
 * 服务端侧该字段不随移动包同步（恒 false），所以跳跃事件由客户端读这里、
 * 再通过 {@code med_abort} 包上报给权威状态机。
 */
@Mixin(LivingEntity.class)
public interface LivingEntityJumpingAccessor {

    @Accessor("jumping")
    boolean battleroyale$isJumping();
}
