package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.tacz.guns.api.item.gun.AbstractGunItem", remap = false)
public abstract class TaczReloadCheckMixin {
    // 该分支在枪械、容量和弹匣模式检查之后，实体备弹检查之前。
    @Inject(method = "canReload", at = @At(value = "INVOKE", target = "Lcom/tacz/guns/resource/pojo/data/gun/GunReloadData;isInfinite()Z"), cancellable = true, require = 0)
    private void br$virtualReserve(LivingEntity shooter, ItemStack gun, CallbackInfoReturnable<Boolean> cir) {
        if (TaczTdmAmmoCompat.active(shooter) && shooter.getMainHandItem() == gun) cir.setReturnValue(true);
    }
}
