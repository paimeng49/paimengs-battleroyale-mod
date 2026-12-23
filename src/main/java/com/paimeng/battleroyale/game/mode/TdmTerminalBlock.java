package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.network.TdmTerminalSync;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.BlockHitResult;

public final class TdmTerminalBlock extends Block {
    public TdmTerminalBlock() { super(Properties.of().strength(2f).noOcclusion()); }

    @Override public InteractionResult use(BlockState state, Level level, BlockPos pos, Player player,
                                            InteractionHand hand, BlockHitResult hit) {
        if (player instanceof ServerPlayer serverPlayer) TdmTerminalSync.open(serverPlayer, pos);
        return InteractionResult.sidedSuccess(level.isClientSide);
    }
}
