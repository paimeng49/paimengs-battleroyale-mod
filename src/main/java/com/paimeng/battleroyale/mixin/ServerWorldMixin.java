package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.map.EditWorldManager;
import net.minecraft.server.level.ServerLevel;
import com.paimeng.battleroyale.game.FrozenMode;
import com.paimeng.battleroyale.map.ReadOnlyLevelData;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
public abstract class ServerWorldMixin {
    // 比赛阶段计时器负责切换天气，防止原版随机天气和全服广播干扰其他维度。
    @Inject(method = "advanceWeatherCycle", at = @At("HEAD"), cancellable = true)
    private void battleroyale$matchWeather(CallbackInfo ci) {
        if (((ServerLevel)(Object)this).getLevelData() instanceof ReadOnlyLevelData.FrozenWeather) ci.cancel();
    }

    @Redirect(method = "tickChunk", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/biome/Biome;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"))
    private Biome.Precipitation battleroyale$snowfall(Biome biome, BlockPos pos) {
        return FrozenMode.snowing((ServerLevel)(Object)this) ? Biome.Precipitation.SNOW : biome.getPrecipitationAt(pos);
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"), cancellable = true)
    private void battleroyale$skipIdleEditWorld(java.util.function.BooleanSupplier shouldKeepTicking, CallbackInfo ci) {
        ServerLevel world = (ServerLevel) (Object) this;
        if (EditWorldManager.shouldSkipTick(world)) {
            ci.cancel();
        }
    }
}
