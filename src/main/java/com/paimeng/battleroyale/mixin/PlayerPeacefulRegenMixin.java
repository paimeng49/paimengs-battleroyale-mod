package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.game.mode.BattleModeRegistry;
import com.paimeng.battleroyale.match.RoomManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Player.class)
public abstract class PlayerPeacefulRegenMixin {
    // 只拦截 aiStep 中和平难度专有的每秒回血，不改饥饿、药水或自然恢复游戏规则。
    @Redirect(method = "aiStep()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;heal(F)V"))
    private void battleroyale$skipPeacefulMatchHeal(Player player, float amount) {
        if (player instanceof ServerPlayer serverPlayer) {
            try (var scope = RoomManager.enter(serverPlayer)) {
                var room = RoomManager.current();
                if (room.phase() == GamePhase.RUNNING && RoomManager.owns(serverPlayer)) {
                    switch (room.mode().modeId()) {
                        case BattleModeRegistry.CLASSIC, BattleModeRegistry.FROZEN,
                             BattleModeRegistry.TDM, BattleModeRegistry.ASSAULT -> { return; }
                    }
                }
            }
        }
        player.heal(amount);
    }
}
