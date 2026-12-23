package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.client.FrozenHud;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LevelRenderer.class)
public abstract class FrozenRendererMixin {
    @Shadow private ClientLevel level;

    // 沙漠等干燥群系会在查询降水类型前直接跳过渲染。
    @Redirect(method = "renderSnowAndRain", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/biome/Biome;hasPrecipitation()Z"))
    private boolean battleroyale$allowSnow(Biome biome) {
        return FrozenHud.snowing(level) || biome.hasPrecipitation();
    }

    @Redirect(method = {"renderSnowAndRain", "tickRain"}, require = 2, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/biome/Biome;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"))
    private Biome.Precipitation battleroyale$renderSnow(Biome biome, BlockPos pos) {
        return FrozenHud.snowing(level) ? Biome.Precipitation.SNOW : biome.getPrecipitationAt(pos);
    }
}
