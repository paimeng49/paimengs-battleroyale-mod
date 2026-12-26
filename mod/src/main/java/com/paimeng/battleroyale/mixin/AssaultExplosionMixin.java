package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.AssaultObjective;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(Explosion.class)
abstract class AssaultExplosionMixin {
    @Shadow @Final private Level level;
    @Shadow public abstract List<BlockPos> getToBlow();

    @Inject(method = "finalizeExplosion", at = @At("HEAD"))
    private void battleroyale$protectObjective(boolean particles, CallbackInfo ci) {
        var area = AssaultObjective.at(level);
        if (area != null) getToBlow().removeIf(area::contains);
    }
}
