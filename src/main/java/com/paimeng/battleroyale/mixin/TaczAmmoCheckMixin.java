package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.tacz.guns.entity.shooter.LivingEntityAmmoCheck", remap = false)
public abstract class TaczAmmoCheckMixin {
    @org.spongepowered.asm.mixin.Unique private LivingEntity br$shooter;

    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void br$capture(LivingEntity shooter, CallbackInfo ci) {
        br$shooter = shooter;
        TaczTdmAmmoCompat.hookApplied();
    }

}
