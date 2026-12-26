package com.paimeng.battleroyale.item;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.game.ReviveManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.level.Level;

/**
 * [REVIVE-R246] 自救器：倒地时<b>右键点一下</b>起 10 秒读条的消耗品。
 *
 * <p>与 {@link MedicalItem} 同构——完全脱离原版长按 {@code usingItem} 体系：
 * 客户端分支不做任何预测（返回 fail），服务端分支把请求转交
 * {@link ReviveManager}（倒地校验、计时、打断、结算、进度条同步全在那里）。
 * 旧版「{@code startUsingItem} + DownedManager 每 tick 查 isUsingItem」已废弃——
 * 原版默认 32 tick 收条 + 松键打断，导致自救器 200 tick 永远走不完、完全无法使用。
 */
public final class SelfReviverItem extends Item {
    public SelfReviverItem(Item.Properties settings) {
        super(settings);
    }

    /** 不播原版进食动画：视觉反馈由 HUD 中央进度条负责（与打药一致）。 */
    @Override
    public UseAnim getUseAnimation(ItemStack stack) {
        return UseAnim.NONE;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player user, InteractionHand hand) {
        ItemStack stack = user.getItemInHand(hand);
        if (level.isClientSide) {
            return InteractionResultHolder.fail(stack); // 不做客户端预测，提示由服务端下发
        }
        if (user instanceof ServerPlayer serverPlayer) {
            return RoomManager.call(serverPlayer, () -> ReviveManager.current().beginSelfRevive(serverPlayer, hand, stack));
        }
        return InteractionResultHolder.fail(stack);
    }
}
