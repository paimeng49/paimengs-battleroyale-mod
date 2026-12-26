package com.paimeng.battleroyale.game;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;

import net.minecraft.world.level.block.entity.*;
import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityTypeBuilder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;

public final class FuelCampfire extends Block implements EntityBlock {
    public static BlockEntityType<Timer> TIMER;

    public static final class Timer extends BlockEntity {
        private long expires, readyAt;
        private java.util.UUID cook;
        private boolean consumed;
        public boolean cooking() { return cook != null; }
        public int cookingSeconds() {
            return level == null || !cooking() ? 0 : (int)Math.max(0, (readyAt - level.getGameTime() + 19) / 20);
        }
        private void sync() {
            setChanged();
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_CLIENTS);
        }
        private void finish(ServerLevel world) {
            if (!cooking() || world.getGameTime() < readyAt) return;
            var owner = world.getPlayerByUUID(cook);
            cook = null;
            consumed = false;
            sync();
            ItemStack result = new ItemStack(com.paimeng.battleroyale.item.ModItems.GRILLED_PORKCHOP);
            if (owner == null || !owner.isAlive() || owner.isSpectator()) {
                Block.popResource(world, worldPosition.above(), result);
            } else if (!owner.addItem(result)) owner.drop(result, false);
            world.playSound(null, worldPosition, SoundEvents.FIRE_EXTINGUISH, SoundSource.BLOCKS, .45f, 1.7f);
        }
        public Timer(BlockPos pos, BlockState state) { super(TIMER, pos, state); }
        public int seconds() {
            if (level == null || !getBlockState().getValue(LIT)) return 0;
            return (int)Math.max(0, (expires - level.getGameTime() + 19) / 20);
        }
        private void ignite() {
            expires = level.getGameTime() + 1200;
            setChanged();
        }
        @Override protected void saveAdditional(CompoundTag tag) {
            super.saveAdditional(tag);
            tag.putLong("Expires", expires);
            if (cooking()) {
                tag.putUUID("Cook", cook);
                tag.putLong("ReadyAt", readyAt);
                tag.putBoolean("Consumed", consumed);
            }
        }
        @Override public void load(CompoundTag tag) {
            super.load(tag);
            expires = tag.getLong("Expires");
            cook = tag.hasUUID("Cook") ? tag.getUUID("Cook") : null;
            readyAt = tag.getLong("ReadyAt");
            consumed = tag.getBoolean("Consumed");
        }
        @Override public CompoundTag getUpdateTag() { return saveWithoutMetadata(); }
        @Override public ClientboundBlockEntityDataPacket getUpdatePacket() {
            return ClientboundBlockEntityDataPacket.create(this);
        }
    }

    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new Timer(pos, state);
    }

    @Override public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level world, BlockState state, BlockEntityType<T> type) {
        if (world.isClientSide || type != TIMER || !state.getValue(LIT)) return null;
        return (level, pos, current, entity) -> {
            if (!(entity instanceof Timer timer)) return;
            timer.finish((ServerLevel) level);
            if (timer.seconds() == 0) {
                level.setBlockAndUpdate(pos, current.setValue(LIT, false));
                level.playSound(null,pos,SoundEvents.FIRE_EXTINGUISH,SoundSource.BLOCKS,.6f,1);
            }
        };
    }
    private static final BooleanProperty LIT = BlockStateProperties.LIT;
    public static final FuelCampfire BLOCK = new FuelCampfire();

    private FuelCampfire() {
        super(Properties.of().strength(1.5f).sound(SoundType.METAL).noOcclusion()
                .lightLevel(s -> s.getValue(LIT) ? 15 : 0));
        registerDefaultState(defaultBlockState().setValue(LIT, false));
    }

    public static void register() {
        ResourceLocation id = new ResourceLocation("battleroyale", "fuel_campfire");
        Registry.register(BuiltInRegistries.BLOCK, id, BLOCK);
        TIMER = Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, id,
                FabricBlockEntityTypeBuilder.create(Timer::new, BLOCK).build());
        Registry.register(BuiltInRegistries.ITEM, id, new BlockItem(BLOCK, new Item.Properties()));
    }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(LIT);
    }

    @Override public InteractionResult use(BlockState state, Level level, BlockPos pos, Player player,
                                           InteractionHand hand, BlockHitResult hit) {
        ItemStack fuel = player.getItemInHand(hand);
        if (fuel.is(Items.PORKCHOP) && state.getValue(LIT)) {
            if (!level.isClientSide) {
                if (!(level.getBlockEntity(pos) instanceof Timer timer)) return InteractionResult.FAIL;
                long ready = level.getGameTime() + 200;
                if (timer.cooking() || ready > timer.expires) {
                    player.displayClientMessage(net.minecraft.network.chat.Component.literal(timer.cooking()
                            ? "炉上已有猪排，请稍等。" : "火焰不足 10 秒，请等熄火后重新点燃。"), true);
                    return InteractionResult.CONSUME;
                }
                timer.cook = player.getUUID();
                timer.readyAt = ready;
                timer.consumed = !player.getAbilities().instabuild;
                if (timer.consumed) fuel.shrink(1);
                timer.sync();
                level.playSound(null, pos, SoundEvents.CAMPFIRE_CRACKLE, SoundSource.BLOCKS, .8f, 1.2f);
            }
            return InteractionResult.sidedSuccess(level.isClientSide);
        }
        if (!fuel.is(Items.COAL) && !fuel.is(ItemTags.LOGS) && !fuel.is(ItemTags.PLANKS)) return InteractionResult.PASS;
        if (!level.isClientSide && !state.getValue(LIT)) {
            if (!(level.getBlockEntity(pos) instanceof Timer timer)) return InteractionResult.FAIL;
            timer.ignite();
            level.setBlockAndUpdate(pos, state.setValue(LIT,true));
            if (!player.getAbilities().instabuild) fuel.shrink(1);
            level.playSound(null,pos,SoundEvents.FIRECHARGE_USE,SoundSource.BLOCKS,1,1);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override public void onRemove(BlockState state, Level level, BlockPos pos, BlockState next, boolean moving) {
        if (!level.isClientSide && !next.is(this) && level.getBlockEntity(pos) instanceof Timer timer
                && timer.cooking() && timer.consumed) {
            popResource(level, pos, new ItemStack(Items.PORKCHOP));
        }
        super.onRemove(state, level, pos, next, moving);
    }

    @Override public void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        if (level.getBlockEntity(pos) instanceof Timer active) active.finish(level);
        // 仅处理旧存档已排队的熄火事件，不能提前熄灭重新点燃的火。
        if (state.getValue(LIT) && (!(level.getBlockEntity(pos) instanceof Timer timer) || timer.seconds() == 0)) {
            level.setBlockAndUpdate(pos, state.setValue(LIT,false));
            level.playSound(null,pos,SoundEvents.FIRE_EXTINGUISH,SoundSource.BLOCKS,.6f,1);
        }
    }

    @Override public void animateTick(BlockState state, Level level, BlockPos pos, RandomSource random) {
        if (!state.getValue(LIT)) return;
        double x = pos.getX()+.25+random.nextDouble()*.5, z = pos.getZ()+.25+random.nextDouble()*.5;
        level.addParticle(ParticleTypes.FLAME,x,pos.getY()+1,z,0,.02,0);
        level.addParticle(ParticleTypes.SMOKE,x,pos.getY()+1.1,z,0,.05,0);
    }

    static boolean warms(ServerLevel world, BlockPos center) {
        final int r = 6;
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-r,-r,-r), center.offset(r,r,r))) {
            if (center.distSqr(pos) > r*r || !world.hasChunkAt(pos)) continue;
            BlockState state = world.getBlockState(pos);
            if (state.is(BLOCK) && state.getValue(LIT)) return true;
        }
        return false;
    }
}
