package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.game.DeathChestManager;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.*;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.Vec3;
import java.util.HashMap;
import java.util.Map;

/** 每个人机独立计时；只查询已加载区块的方块实体，不遍历整片方块。 */
final class BotLootSearch {
    private final Map<BlockPos,Integer> ignoredUntil=new HashMap<>();
    private BlockPos target;
    private int deadline, nextScan=-1;

    boolean tick(BattleRoyaleBot bot, ServerLevel world) {
        int now=bot.tickCount;
        if(target==null) {
            if(nextScan<0) nextScan=now+bot.getRandom().nextInt(40);
            if(now<nextScan) return false;
            nextScan=now+40;
            ignoredUntil.values().removeIf(t->t<=now);
            target=nearest(bot,world);
            if(target==null) return false;
            deadline=now+200;
            bot.getNavigation().stop();
        }
        if(now>=deadline || !world.hasChunkAt(target) || !world.getBlockState(target).is(Blocks.CHEST)) {
            cancel(bot);
            return false;
        }
        Vec3 center=Vec3.atCenterOf(target);
        if(bot.position().distanceToSqr(center)<=4 && world.clip(new ClipContext(bot.getEyePosition(),center,
                ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,bot)).getBlockPos().equals(target)) {
            if(ordinary(world,target) && world.getBlockEntity(target) instanceof ChestBlockEntity chest) {
                bot.swing(InteractionHand.MAIN_HAND);
                upgrade(bot,chest);
            }
            cancel(bot);
            return false;
        }
        if((deadline-now)%20==0) bot.getNavigation().moveTo(center.x,target.getY(),center.z,1.0);
        return true;
    }

    void cancel(BattleRoyaleBot bot) {
        if(target==null) return;
        ignoredUntil.put(target,bot.tickCount+1200);
        target=null;
        bot.getNavigation().stop();
    }

    private static boolean ordinary(ServerLevel world,BlockPos pos) {
        return world.getBlockState(pos).is(Blocks.CHEST) && !DeathChestManager.isDeathChest(world,pos)
                && !ChestBlock.isChestBlockedAt(world,pos);
    }

    private BlockPos nearest(BattleRoyaleBot bot,ServerLevel world) {
        int x=bot.getBlockX(),z=bot.getBlockZ();
        BlockPos best=null;
        double distance=400;
        for(int cx=(x-20)>>4;cx<=((x+20)>>4);cx++) {
            for(int cz=(z-20)>>4;cz<=((z+20)>>4);cz++) {
                var chunk=world.getChunkSource().getChunkNow(cx,cz);
                if(chunk==null) continue;
                for(var entry:chunk.getBlockEntities().entrySet()) {
                    if(!(entry.getValue() instanceof ChestBlockEntity)) continue;
                    BlockPos pos=entry.getKey();
                    double d=pos.distToCenterSqr(bot.position());
                    if(d<=distance && !ignoredUntil.containsKey(pos) && ordinary(world,pos)) {
                        best=pos;
                        distance=d;
                    }
                }
            }
        }
        return best;
    }

    private static int getItemScore(ItemStack stack) {
        if(stack.isEmpty()) return 0;
        if(stack.is(Items.DIAMOND_SWORD)) return 100;
        if(stack.is(Items.IRON_SWORD)) return 80;
        if(stack.is(Items.STONE_SWORD) || stack.is(Items.STONE_AXE)) return 50;
        if(stack.is(Items.WOODEN_SWORD)) return 20;
        if(stack.getItem() instanceof ArmorItem armor) {
            var material=armor.getMaterial();
            if(material==ArmorMaterials.DIAMOND) return 100;
            if(material==ArmorMaterials.IRON) return 80;
            if(material==ArmorMaterials.CHAIN) return 60;
            if(material==ArmorMaterials.LEATHER) return 30;
        }
        return 0;
    }

    private static void upgrade(BattleRoyaleBot bot,ChestBlockEntity chest) {
        for(int i=0;i<chest.getContainerSize();i++) {
            ItemStack candidate=chest.getItem(i);
            if(candidate.getCount()!=1) continue;
            EquipmentSlot slot;
            if(candidate.getItem() instanceof ArmorItem armor) slot=armor.getEquipmentSlot();
            else if(candidate.getItem() instanceof SwordItem) slot=EquipmentSlot.MAINHAND;
            else continue;
            ItemStack worn=bot.getItemBySlot(slot);
            if(getItemScore(candidate)<=getItemScore(worn)) continue;
            chest.setItem(i,worn);
            bot.setItemSlot(slot,candidate);
            chest.setChanged();
        }
    }
}
