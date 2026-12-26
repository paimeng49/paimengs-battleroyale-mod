package com.paimeng.battleroyale.mixin;

import com.paimeng.battleroyale.game.mode.AssaultObjective;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockItem.class)
abstract class AssaultBlockItemMixin {
    @Shadow public abstract BlockPlaceContext updatePlacementContext(BlockPlaceContext context);
    @Shadow public abstract Block getBlock();

    @Inject(method = "place(Lnet/minecraft/world/item/context/BlockPlaceContext;)Lnet/minecraft/world/InteractionResult;", at = @At("HEAD"), cancellable = true)
    private void battleroyale$protectPlacement(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        var area = AssaultObjective.at(context.getLevel());
        if (area == null || context.getPlayer() == null) return;
        var placement = updatePlacementContext(context);
        if (placement == null) return;
        var pos = placement.getClickedPos();
        var block = getBlock();
        // 床和门等一次写两个位置；从区外伸入区内也不能绕过。
        if (area.contains(pos)
                || ((block instanceof DoorBlock || block instanceof DoublePlantBlock) && area.contains(pos.above()))
                || (block instanceof BedBlock && area.contains(pos.relative(placement.getHorizontalDirection())))) {
            cir.setReturnValue(InteractionResult.FAIL);
        }
    }
}
