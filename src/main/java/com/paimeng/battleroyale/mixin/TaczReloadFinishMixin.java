package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.tacz.guns.entity.shooter.LivingEntityReload", remap = false)
public abstract class TaczReloadFinishMixin {
    @Shadow @Final private LivingEntity shooter;
    @Unique private ItemStack br$reloadingGun;

    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void br$markHook(CallbackInfo ci) {
        TaczTdmAmmoCompat.hookApplied();
    }

    @Inject(method = "lambda$reload$0", at = @At(value = "INVOKE", target = "Lcom/tacz/guns/api/item/gun/AbstractGunItem;startReload"), require = 0)
    private void br$onStart(CallbackInfo ci) {
        br$reloadingGun = shooter instanceof ServerPlayer && TaczTdmAmmoCompat.active(shooter)
                ? shooter.getMainHandItem() : null;
    }

    @Inject(method = "cancelReload", at = @At(value = "INVOKE", target = "Lcom/tacz/guns/api/item/gun/AbstractGunItem;interruptReload"), require = 0)
    private void br$onInterrupt(CallbackInfo ci) {
        br$reloadingGun = null;
    }

    // 仅在 TACZ 发出换弹完成事件时执行，早于它发送完成消息。
    @ModifyArg(method = "tickReloadState", at = @At(value = "INVOKE", target = "Lcom/tacz/guns/api/event/common/GunFinishReloadEvent;<init>"), index = 1, require = 0)
    private ItemStack br$finishReload(ItemStack gun) {
        boolean sameGun = br$reloadingGun == gun;
        br$reloadingGun = null;
        if (sameGun && shooter instanceof ServerPlayer player && player.getMainHandItem() == gun
                && TaczTdmAmmoCompat.active(player)) {
            TaczTdmAmmoCompat.fillMagazine(player, gun);
        }
        return gun;
    }
}
