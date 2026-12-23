package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.zone.ZoneManager;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.event.EventBus;
import com.paimeng.battleroyale.event.PlayerEliminatedEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.phys.Vec3;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.*;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.ai.attributes.*;
import net.minecraft.world.item.*;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.util.Mth;

public final class BattleRoyaleBot extends PathfinderMob {
    public GameMap map;
    private enum State { IDLE, LOOTING, ZONE_RUN, COMBAT }
    private final BotLootSearch loot=new BotLootSearch();
    private Vec3 checkpoint;
    private int checkAt, detourUntil;
    private State state = State.IDLE;
    private int botAttackCooldown = 0;
    
    public BattleRoyaleBot(EntityType<? extends PathfinderMob> type, Level level) {
        super(type,level);
        setPersistenceRequired();
        for (var slot : EquipmentSlot.values()) setDropChance(slot,0);
        getNavigation().setCanFloat(true);
    }
    private BlockPos landing;
    private ItemStack supplies=ItemStack.EMPTY;
    public void prepareSpawn(BlockPos ground,double altitude) {
        setItemSlot(EquipmentSlot.MAINHAND,new ItemStack(random.nextInt(5)==0?Items.STONE_AXE:Items.IRON_SWORD));
        int armor=random.nextInt(10);
        if(armor==0) {
            setItemSlot(EquipmentSlot.HEAD,new ItemStack(Items.CHAINMAIL_HELMET));
            setItemSlot(EquipmentSlot.CHEST,new ItemStack(Items.CHAINMAIL_CHESTPLATE));
            setItemSlot(EquipmentSlot.LEGS,new ItemStack(Items.CHAINMAIL_LEGGINGS));
            setItemSlot(EquipmentSlot.FEET,new ItemStack(Items.CHAINMAIL_BOOTS));
        } else if(armor<=4) setItemSlot(EquipmentSlot.HEAD,new ItemStack(Items.IRON_HELMET));
        supplies=new ItemStack(ModItems.BANDAGE,2+random.nextInt(2));
        double y=ground.getY();
        if(Double.isFinite(altitude)) {
            landing=ground;
            y=Math.max(y+4,altitude);
            addEffect(new MobEffectInstance(MobEffects.SLOW_FALLING,1200,0,false,false));
        }
        moveTo(ground.getX()+.5,y,ground.getZ()+.5,random.nextFloat()*360,0);
    }
    public ItemStack takeSupplies() {
        ItemStack result=supplies;
        supplies=ItemStack.EMPTY;
        return result;
    }
    private boolean descending(ServerLevel world) {
        if(landing==null) return false;
        fallDistance=0;
        if(!onGround() && getY()>landing.getY() && tickCount<1200) return true;
        if(!blockPosition().equals(landing) && world.isEmptyBlock(landing) && world.isEmptyBlock(landing.above())
                && world.getBlockState(landing.below()).isSolidRender(world,landing.below())) {
            teleportTo(landing.getX()+.5,landing.getY(),landing.getZ()+.5);
            setDeltaMovement(Vec3.ZERO);
        }
        removeEffect(MobEffects.SLOW_FALLING);
        landing=null;
        wander();
        return false;
    }
    public static AttributeSupplier.Builder createAttributes() {
        return createMobAttributes().add(Attributes.MOVEMENT_SPEED,.29).add(Attributes.ATTACK_DAMAGE,1).add(Attributes.FOLLOW_RANGE,24);
    }
    private static final net.minecraft.resources.ResourceKey<net.minecraft.world.damagesource.DamageType> BOT_MELEE =
            net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DAMAGE_TYPE,
                    new net.minecraft.resources.ResourceLocation("battleroyale", "bot_melee"));

    private ServerPlayer pursuit;

    public static boolean canHarass(ServerPlayer player) {
        var id=player.getUUID();
        return player.isAlive() && !player.isRemoved() && !player.isSpectator() && !player.isCreative()
                && MatchTeamManager.current().isAssigned(id) && !MatchTeamManager.current().wasEliminatedThisMatch(id)
                && !DownedManager.current().isDowned(id) && !DownedManager.current().isEliminated(id)
                && !WarmupManager.current().isInvincible(id) && !FlightManager.current().isInvincible(id);
    }
    public void harass(ServerPlayer player) {
        pursuit=player;
        setTarget(player);
        walk(player.getX(),player.getZ(),1.2);
    }
    private boolean enemy(LivingEntity e) {
        if (e == this || !e.isAlive() || e.isSpectator() || distanceToSqr(e) > 400) return false;
        var id = e.getUUID();
        if (!MatchTeamManager.current().isAssigned(id) || MatchTeamManager.current().wasEliminatedThisMatch(id) || MatchTeamManager.current().isTeammate(getUUID(), id)) return false;
        if (e instanceof ServerPlayer player) {
            return !player.isCreative() && !WarmupManager.current().isInvincible(id)
                    && !FlightManager.current().isInvincible(id);
        }
        return e instanceof BattleRoyaleBot;
    }

    private void strike(LivingEntity target) {
        if (botAttackCooldown > 0) return;
        botAttackCooldown = 20;
        swing(net.minecraft.world.InteractionHand.MAIN_HAND);
        if (target instanceof ServerPlayer player) {
            float damage = (float)getAttributeValue(Attributes.ATTACK_DAMAGE);
            DamageSource source = damageSources().mobAttack(this);
            // 和平难度下原版会把生物对玩家的伤害归零，比赛近战仍须经过护甲和盾牌结算。
            if (level().getDifficulty() == net.minecraft.world.Difficulty.PEACEFUL) {
                var types = level().registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.DAMAGE_TYPE);
                var melee = types.getHolder(BOT_MELEE);
                if (melee.isPresent()) source = new DamageSource(melee.get(), this);
            }
            // 倒地血池消耗伤害后也会返回 false，每次挥刀只结算一次。
            player.hurt(source, damage);
        } else {
            doHurtTarget(target);
        }
    }
    private void walk(double x,double z,double speed) {
        double dx=x-getX(), dz=z-getZ(), scale=16/Math.max(16,Math.hypot(dx,dz));
        x=getX()+dx*scale; z=getZ()+dz*scale;
        int y=level().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,Mth.floor(x),Mth.floor(z));
        getNavigation().moveTo(x,y,z,speed);
    }
    private void wander() {
        walk(Mth.clamp(getX()+random.nextInt(29)-14,Math.min(map.minX,map.maxX),Math.max(map.minX,map.maxX)),
             Mth.clamp(getZ()+random.nextInt(29)-14,Math.min(map.minZ,map.maxZ),Math.max(map.minZ,map.maxZ)),.9);
    }
    // 兜底防卡：生成后立刻朝向白圈（下一圈）中心，并马上给出一个寻路目标，杜绝原地发呆。
    public void faceZoneCenter() {
        if(!(level() instanceof ServerLevel world)) return;
        double tx,tz;
        var zone=ZoneManager.current().runtimeAt(world.dimension());
        if(zone!=null) {
            var snapshot=zone.snapshot();
            if(snapshot.whiteRadius()>0) { tx=snapshot.whiteCenterX(); tz=snapshot.whiteCenterZ(); }
            else { tx=zone.liveCenterX(); tz=zone.liveCenterZ(); }
        } else if(map!=null) {
            tx=(map.minX+map.maxX)/2.0; tz=(map.minZ+map.maxZ)/2.0;
        } else return;
        double dx=tx-getX(), dz=tz-getZ(), d=Math.hypot(dx,dz);
        if(d<1) return;
        setRot((float)(Math.toDegrees(Math.atan2(dz,dx))-90.0),0.0F);
        double step=Math.min(18.0,d);
        getNavigation().moveTo(getX()+dx/d*step,getY(),getZ()+dz/d*step,1.0);
    }
    private void recoverIfStuck() {
        if(tickCount<checkAt) return;
        if(checkpoint!=null && position().distanceToSqr(checkpoint)<1) {
            loot.cancel(this);
            state=State.IDLE;
            getNavigation().stop();
            wander();
            detourUntil=tickCount+20;
        }
        checkpoint=position();
        checkAt=tickCount+100;
    }
    @Override public void tick() {
        super.tick();
        if(!(level() instanceof ServerLevel world) || !isAlive()) return;
        if(map==null || !MatchTeamManager.current().isAssigned(getUUID())) {discard();return;}
        if (botAttackCooldown > 0) botAttackCooldown--;
        int clock=tickCount+getId();
        if(clock%20==0) BotManager.current().track(world,this);
        GamePhase phase=GameManager.current().getPhase();
        if((phase!=GamePhase.FLIGHT && phase!=GamePhase.RUNNING) || descending(world)) return;
        if(isInWater()) getJumpControl().jump();
        if(phase==GamePhase.FLIGHT) {
            recoverIfStuck();
            if(clock%20==0 && getNavigation().isDone()) wander();
            return;
        }
        var zone=ZoneManager.current().runtimeAt(world.dimension());
        boolean outside = zone != null && zone.isOutside(getX(), getZ());
        if(pursuit!=null && (outside || pursuit.level()!=world || !canHarass(pursuit)
                || MatchTeamManager.current().isTeammate(getUUID(),pursuit.getUUID()) || distanceToSqr(pursuit)>60*60)) {
            pursuit=null;
            getNavigation().stop();
            state=State.IDLE;
        }
        LivingEntity target = pursuit;
        double best = target==null ? Double.POSITIVE_INFINITY : distanceToSqr(target);
        boolean inReach = best<=9 && hasLineOfSight(target);
        // 圈外仍能还击，但不为追逐远处目标放弃跑圈。优先选能直接打到的敌人。
        for (var candidate : world.getEntitiesOfClass(LivingEntity.class,
                getBoundingBox().inflate(outside ? 3 : 20), this::enemy)) {
            double distance = distanceToSqr(candidate);
            boolean reachable = distance <= 9.0 && hasLineOfSight(candidate);
            if (!reachable && (outside || inReach || pursuit!=null)) continue;
            // 同样能打到（或都在追击范围）时，优先锁定真人，再按距离选最近的。
            if (reachable == inReach && target != null) {
                boolean human = candidate instanceof ServerPlayer;
                if (human != (target instanceof ServerPlayer)) {
                    if (!human) continue;
                } else if (distance >= best) continue;
            }
            target = candidate;
            best = distance;
            inReach = reachable;
        }
        this.setTarget(target);
        if (target != null) {
            this.getLookControl().setLookAt(target, 30.0F, 30.0F);
            loot.cancel(this);
            if (inReach) {
                this.getNavigation().stop();
                checkpoint = null;
                detourUntil = 0;
                state = State.COMBAT;
                strike(target);
                return;
            }
        }
        recoverIfStuck();
        if(outside) {
            setTarget(null);
            loot.cancel(this);
            if(tickCount>=detourUntil && (state!=State.ZONE_RUN || clock%15==0)) walk(zone.liveCenterX(),zone.liveCenterZ(),1.2);
            state=State.ZONE_RUN;
            return;
        }
        if(target!=null) {
            if(tickCount>=detourUntil && (state!=State.COMBAT || clock%8==0 || getNavigation().isDone())) {
                if(best>20*20) walk(target.getX(),target.getZ(),1.2);
                else getNavigation().moveTo(target,1.2);
            }
            state=State.COMBAT;
        } else {
            if(state!=State.IDLE && state!=State.LOOTING) getNavigation().stop();
            state=tickCount>=detourUntil && loot.tick(this,world) ? State.LOOTING : State.IDLE;
            if(state==State.IDLE && clock%20==0 && getNavigation().isDone()) wander();
        }
    }
    @Override public boolean hurt(DamageSource source,float amount) {
        if (level().isClientSide) return false;
        try (var scope = com.paimeng.battleroyale.match.RoomManager.enter(this)) {
            return GameManager.current().getPhase()==GamePhase.RUNNING && (source.getEntity()==null || !MatchTeamManager.current().isTeammate(getUUID(),source.getEntity().getUUID())) && super.hurt(source,amount);
        }
    }
    @Override public void die(DamageSource source) {
        if (level() instanceof ServerLevel level && com.paimeng.battleroyale.game.mode.TeamDeathmatch.interceptBotDeath(this, source, level)) return;
        if(level() instanceof ServerLevel world && MatchTeamManager.current().eliminateBot(getUUID(),world.getServer())) {
            BotManager.current().release(world,getUUID());
            DeathChestManager.botChest(world,this);
            net.minecraft.world.entity.Entity direct = source.getEntity();
            if (direct == null && source.getDirectEntity() instanceof net.minecraft.world.entity.projectile.Projectile projectile) {
                direct = projectile.getOwner();
            }
            net.minecraft.world.entity.LivingEntity killer = direct instanceof net.minecraft.world.entity.LivingEntity living ? living : null;
            EventBus.INSTANCE.publish(new PlayerEliminatedEvent(this, source, killer, false, false, false, world.getServer()));
        }
        super.die(source);
    }
}
