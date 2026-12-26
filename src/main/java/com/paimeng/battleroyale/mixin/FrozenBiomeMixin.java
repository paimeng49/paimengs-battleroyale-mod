package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.FrozenMode;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Biome.class)
public abstract class FrozenBiomeMixin {
    // 只绕过温度判断，保留原版积雪的亮度、地面、空间等限制。
    @Redirect(method = "shouldSnow", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/biome/Biome;warmEnoughToRain(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean battleroyale$coldDuringStorm(Biome biome, BlockPos pos, LevelReader world, BlockPos target) {
        if (world instanceof ServerLevel server && FrozenMode.snowing(server)) return false;
        return biome.warmEnoughToRain(pos);
    }
}
