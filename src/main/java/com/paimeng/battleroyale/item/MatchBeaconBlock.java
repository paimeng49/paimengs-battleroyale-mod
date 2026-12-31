package com.paimeng.battleroyale.item;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

public final class MatchBeaconBlock extends Block {
    private static final VoxelShape SHAPE = Shapes.or(
            box(0, 0, 0, 16, 2.2, 16), box(0.8, 2.2, 0.8, 15.2, 8.2, 15.2),
            box(0, 2.2, 0, 3, 10, 3), box(13, 2.2, 0, 16, 10, 3),
            box(0, 2.2, 13, 3, 10, 16), box(13, 2.2, 13, 16, 10, 16),
            box(4, 8.2, 4, 12, 13, 12), box(4.6, 13.75, 5.6, 11.4, 15.35, 10.4));

    public MatchBeaconBlock() { super(Properties.of().strength(2f).sound(SoundType.METAL).noOcclusion()); }

    @Override public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return SHAPE;
    }
}
