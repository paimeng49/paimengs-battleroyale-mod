package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.tacz.guns.item.ModernKineticGunScriptAPI", remap = false)
public abstract class TaczReloadAmmoMixin {
    @Shadow public abstract LivingEntity getShooter();
    @Shadow public abstract ItemStack getItemStack();
    @Shadow public abstract int getReloadStateType();

    @Unique
    private boolean br$usingVirtualReserve() {
        var shooter = getShooter();
        // 此版本脚本 API 的 NOT_RELOADING 为 0；开火和普通拉栓不走虚拟备弹。
        return shooter instanceof ServerPlayer && getReloadStateType() != 0
                && shooter.getMainHandItem() == getItemStack() && TaczTdmAmmoCompat.active(shooter);
    }

    @Inject(method = "hasAmmoToConsume()Z", at = @At("HEAD"), cancellable = true, require = 0)
    private void br$hasVirtualReserve(CallbackInfoReturnable<Boolean> cir) {
        if (br$usingVirtualReserve()) cir.setReturnValue(true);
    }

    @Inject(method = "consumeAmmoFromPlayer(I)I", at = @At("HEAD"), cancellable = true, require = 0)
    private void br$consumeVirtualReserve(int amount, CallbackInfoReturnable<Integer> cir) {
        // 默认装填和枪包脚本共用此入口；实际写入枪械仍由 TACZ 执行。
        if (br$usingVirtualReserve()) cir.setReturnValue(amount);
    }
}
