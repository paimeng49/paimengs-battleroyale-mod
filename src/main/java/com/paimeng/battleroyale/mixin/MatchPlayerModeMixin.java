package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.MatchPlayerMode;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
public abstract class MatchPlayerModeMixin implements MatchPlayerMode {
    @Unique private static final String battleroyale$MODE = "BattleroyaleMatchOriginalMode";
    @Unique private static final String battleroyale$LEGACY_MODE = "BattleroyaleAssaultOriginalMode";
    @Unique private GameType battleroyale$originalMode;

    @Override public GameType battleroyale$getOriginalMode() {
        return battleroyale$originalMode;
    }

    @Override public void battleroyale$setOriginalMode(GameType mode) {
        battleroyale$originalMode = mode;
    }

    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void battleroyale$saveMode(CompoundTag tag, CallbackInfo ci) {
        if (battleroyale$originalMode != null) {
            tag.putInt(battleroyale$MODE, battleroyale$originalMode.getId());
        }
    }

    @Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
    private void battleroyale$loadMode(CompoundTag tag, CallbackInfo ci) {
        battleroyale$originalMode = null;
        // r313 的攻防玩家可能还带着一笔未恢复的记录。
        String key = tag.contains(battleroyale$MODE, Tag.TAG_INT) ? battleroyale$MODE : battleroyale$LEGACY_MODE;
        if (!tag.contains(key, Tag.TAG_INT)) return;
        int id = tag.getInt(key);
        for (GameType mode : GameType.values()) {
            if (mode.getId() == id) {
                battleroyale$originalMode = mode;
                break;
            }
        }
    }

    @Inject(method = "restoreFrom", at = @At("TAIL"))
    private void battleroyale$copyMode(ServerPlayer oldPlayer, boolean alive, CallbackInfo ci) {
        battleroyale$originalMode = ((MatchPlayerMode) oldPlayer).battleroyale$getOriginalMode();
    }
}
