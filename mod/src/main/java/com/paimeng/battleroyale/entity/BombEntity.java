package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.zone.RedZoneManager;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * [BR-REDZONE 模块四] 轰炸区炸弹实体：高空下落、落地爆炸。
 *
 * <p>与 {@link AirdropEntity} 同款的「服务端权威运动学」：不挂重力，每 tick 固定
 * 下坠速度，碰到实心方块 / 水面就引爆。爆炸走原版
 * {@link Level#explode(Entity, double, double, double, float, boolean,
 * Level.ExplosionInteraction)} 的 {@code NONE} 档——
 * <b>不破坏任何地形方块</b>，但音效（原版 GENERIC_EXPLODE）、粒子、
 * 以及 5 格内的玩家伤害（不区分敌我）全部由原版爆炸管线完成，
 * 伤害曲线随距离衰减，贴脸最痛、边缘接近挠痒。
 *
 * <p>实体打不完、炸不烂（{@link #hurt} 恒 false）：它是计时引信，不是可交互物。
 */
public final class BombEntity extends Entity {

    /** 下坠速度（格/tick）：比空投快得多，-2.6 ≈ 200 格高度 1.3 秒砸地，有"炸弹感"。 */
    public static final double FALL_SPEED = -2.6D;

    /**
     * 爆炸威力 2.5：原版爆炸伤害覆盖约 2.5×2=5 格（需求模块四 2：周围 5 格内受伤），
     * 贴脸伤害约 10~15（无甲基本半血到阵亡），随距离线性衰减。
     */
    public static final float EXPLOSION_POWER = 2.5F;

    /** 引爆后（或任何路径进入 remove）不再重复处理。 */
    private boolean detonated = false;

    public BombEntity(EntityType<? extends BombEntity> type, Level level) {
        super(type, level);
        this.noCulling = true;
        this.setNoGravity(true);
    }

    @Override
    public void tick() {
        super.tick();
        if (level().isClientSide || detonated) {
            return;
        }
        this.setNoGravity(true);
        this.setDeltaMovement(0.0D, FALL_SPEED, 0.0D);
        this.move(MoverType.SELF, this.getDeltaMovement());

        // 掉穿世界底部（理论上弱排水后到不了）：原地引爆，绝不带实体穿地。
        if (getY() <= level().getMinBuildHeight() + 1) {
            detonate((ServerLevel) level());
            return;
        }
        BlockPos below = BlockPos.containing(getX(), getY() - 0.2D, getZ());
        BlockState state = level().getBlockState(below);
        // 实心方块 or 流体（水面也算落地：轰炸区边缘可能盖住河道）。
        if ((!state.isAir() && state.isSolid()) || !level().getFluidState(below).isEmpty()) {
            detonate((ServerLevel) level());
        }
    }

    /** 服务端引爆：NONE 交互档 = 不拆地形、不刷方块掉落，只留声光与伤害。 */
    private void detonate(ServerLevel world) {
        if (detonated) {
            return;
        }
        detonated = true;
        try {
            // [r245] 先登记爆炸点位，再引爆：致死伤害在 explode 调用内同步发生，
            // KillFeed 的淘汰播报靠这条标记反查出「被轰炸区炸飞了」。
            RedZoneManager.current().markBlast(world, getX(), getY() + 0.3D, getZ());
            // [r264 和平模式修复] 伤害源换成自定义类型 battleroyale:red_zone_blast（scaling = never）。
            // 原版爆炸伤害类型 minecraft:explosion 是 scaling = "always"，而 1.20.1 的
            // Player#hurt 开头按难度缩放伤害：和平模式直接把伤害置 0 并 return false，
            // 简单模式还砍半、困难模式 ×1.5——于是服务器开和平（大逃杀服的常见配置）时
            // 轰炸区只剩声光与击退，一点血不掉。换成不随难度缩放的同款爆炸伤害类型后，
            // 任何难度下伤害一致，爆炸保护附魔与护甲减免照旧生效。
            world.explode(null, RedZoneManager.blastSource(world), null,
                    getX(), getY() + 0.3D, getZ(),
                    EXPLOSION_POWER, false, Level.ExplosionInteraction.NONE);
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.warn("[BR-REDZONE] 炸弹引爆异常（坐标 {} {} {}）",
                    getX(), getY(), getZ(), t);
        }
        discard();
    }

    @Override
    protected void defineSynchedData() {
    }

    @Override
    protected void readAdditionalSaveData(CompoundTag tag) {
    }

    @Override
    protected void addAdditionalSaveData(CompoundTag tag) {
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return new ClientboundAddEntityPacket(this);
    }

    @Override
    public boolean isPickable() {
        return false;
    }

    /** 打不完也炸不烂：对局结束时随维度清理自然消失。 */
    @Override
    public boolean hurt(net.minecraft.world.damagesource.DamageSource source, float amount) {
        return false;
    }
}
