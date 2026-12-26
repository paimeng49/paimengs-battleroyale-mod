package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;

import java.text.DecimalFormat;

@Pseudo
@Mixin(targets = "com.tacz.guns.client.gui.overlay.GunHudOverlay", remap = false)
public abstract class TaczReserveHudMixin {
    // 只替换 TACZ 枪械界面里的备弹数字，不碰当前弹匣数。
    @Redirect(method = "render", slice = @Slice(from = @At(value = "FIELD",
            target = "Lcom/tacz/guns/client/gui/overlay/GunHudOverlay;INVENTORY_AMMO_FORMAT:Ljava/text/DecimalFormat;")),
            at = @At(value = "INVOKE", target = "Ljava/text/DecimalFormat;format(J)Ljava/lang/String;"), require = 0)
    private static String br$formatReserve(DecimalFormat format, long count) {
        return TaczTdmAmmoCompat.active(Minecraft.getInstance().player) ? "∞" : format.format(count);
    }
}
