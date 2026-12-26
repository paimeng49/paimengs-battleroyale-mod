package com.paimeng.battleroyale.item;

import com.paimeng.battleroyale.game.FrozenMode;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

final class GrilledPorkchopItem extends Item {
    GrilledPorkchopItem() {
        super(new Properties().food(new FoodProperties.Builder().nutrition(2).saturationMod(0)
                .meat().alwaysEat().build()));
    }

    @Override public InteractionResultHolder<ItemStack> use(Level world, Player player, InteractionHand hand) {
        player.startUsingItem(hand);
        return InteractionResultHolder.consume(player.getItemInHand(hand));
    }

    @Override public int getUseDuration(ItemStack stack) { return 20; }

    @Override public ItemStack finishUsingItem(ItemStack stack, Level world, LivingEntity eater) {
        ItemStack result = super.finishUsingItem(stack, world, eater);
        if (eater instanceof ServerPlayer player) FrozenMode.warm(player, 2, "炭烤猪排");
        return result;
    }
}
