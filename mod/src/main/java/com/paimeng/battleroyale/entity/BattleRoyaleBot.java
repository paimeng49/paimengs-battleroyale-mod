package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.game.*;
import com.paimeng.battleroyale.game.mode.AssaultMode;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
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
import net.minecraft.core.NonNullList;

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
    private final NonNullList<ItemStack> botHotbar = NonNullList.withSize(9, ItemStack.EMPTY);
    /** 人机自己的 9 格快捷栏，供垫脚/填沟按方块扣数量，不共用静态数据。 */
    public NonNullList<ItemStack> botHotbar() { return botHotbar; }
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
        // 少量垫脚方块：用完就放弃 pillar，不再凭空放泥土。
        botHotbar.set(0, new ItemStack(Items.COBBLESTONE, 4));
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
        if (e == this || !e.isAlive() || e.isSpectator() || distanceToSqr(e) > (gun == null ? 400 : gun.range() * gun.range())) return false;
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
        teamNavigation.tickEdits(world);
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
        if (TeamDeathmatch.selected()) return; // 团队竞技的移动统一从巡逻或追敌入口发起。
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
    private BotGun gun;
    private LivingEntity gunTarget;

    public void equipGun(java.util.List<ItemStack> items) {
        var guns = items.stream().filter(BotGun::usable).toList();
        if (guns.isEmpty()) return;
        var held = guns.get(random.nextInt(guns.size())).copy();
        held.setCount(1);
        gun = new BotGun(held);
        setItemSlot(EquipmentSlot.OFFHAND, getMainHandItem());
        setItemSlot(EquipmentSlot.MAINHAND, held);
    }

    private BlockPos assaultHome;
    private LivingEntity assaultTarget;
    private final BotNavigation teamNavigation = new BotNavigation(this);

    public void setAssaultHome(BlockPos pos) { assaultHome = pos.immutable(); }

    // 两种模式共享选敌；只在开火时额外检查弹道，不在每刻重扫周围单位。
    private boolean tickGun(ServerLevel world, int clock, boolean assault, boolean attacker) {
        gun.tick(getMainHandItem());
        if (gunTarget != null && (gunTarget.level() != world || gunTarget.isRemoved() || !enemy(gunTarget)
                || (assault && !AssaultMode.isEnemy(this, gunTarget)))) gunTarget = null;
        if (clock % 10 == 0) {
            gunTarget = world.getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(gun.range()),
                    e -> enemy(e) && (!assault || (AssaultMode.isEnemy(this, e) && (attacker
                            || assaultHome.distToCenterSqr(e.getX(), e.getY(), e.getZ()) <= 32 * 32)))
                            && hasLineOfSight(e))
                    .stream().min(java.util.Comparator.comparingDouble(this::distanceToSqr)).orElse(null);
        }
        setTarget(gunTarget);
        if (gunTarget == null) return false;
        getLookControl().setLookAt(gunTarget, 30, 30);
        if (!attacker && !teamNavigation.isEditing()) teamNavigation.stop();
        if (assault && !attacker && distanceToSqr(gunTarget) <= 9 && hasLineOfSight(gunTarget)) {
            strike(gunTarget);
        } else gun.fire(world, this, gunTarget);
        return true;
    }

    private void tickAssault(ServerLevel world, int clock) {
        if (assaultHome == null) return;
        boolean attacker = AssaultMode.team(this) == AssaultMode.ATTACK;
        if (gun != null) {
            boolean engaging = tickGun(world, clock, true, attacker);
            if (!attacker && engaging) return;
        } else if (tickAssaultMelee(world, clock, attacker)) return;
        tickAssaultRoute(world, attacker);
    }

    private boolean tickAssaultMelee(ServerLevel world, int clock, boolean attacker) {
        if (assaultTarget != null && (!enemy(assaultTarget) || !AssaultMode.isEnemy(this, assaultTarget))) assaultTarget = null;
        if (clock % 10 == 0) {
            double radius = attacker ? 3 : 20;
            assaultTarget = world.getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(radius),
                            e -> enemy(e) && AssaultMode.isEnemy(this, e) && hasLineOfSight(e)
                                    && (attacker ? distanceToSqr(e) <= 9 : !teamNavigation.ignores(e.getUUID())
                                    && assaultHome.distToCenterSqr(e.getX(), e.getY(), e.getZ()) <= 32 * 32))
                    .stream().min(java.util.Comparator.comparingDouble(this::distanceToSqr)).orElse(null);
        }
        setTarget(assaultTarget);
        if (assaultTarget != null) {
            getLookControl().setLookAt(assaultTarget, 30, 30);
            if (distanceToSqr(assaultTarget) <= 9 && hasLineOfSight(assaultTarget)) {
                if (!attacker && !teamNavigation.isEditing()) teamNavigation.stop();
                strike(assaultTarget);
                return !attacker;
            }
        }
        return false;
    }

    private void tickAssaultRoute(ServerLevel world, boolean attacker) {
        if (attacker) {
            var area = map.assaultObjective;
            if (area == null || area.bounds().contains(position())) return;
            var nearest = new BlockPos(Mth.clamp(getBlockX(), area.minX(), area.maxX()),
                    Mth.clamp(getBlockY(), area.minY(), area.maxY()), Mth.clamp(getBlockZ(), area.minZ(), area.maxZ()));
            teamNavigation.tick(world, nearest, area, 1.18, true, area);
        } else if (assaultTarget != null && !teamNavigation.ignores(assaultTarget.getUUID())) {
            teamNavigation.tick(world, assaultTarget.blockPosition(), assaultTarget.getUUID(), 1.15, true, null);
        } else if (assaultHome.distToCenterSqr(getX(), getY(), getZ()) > 12 * 12 && !teamNavigation.ignores("返回出生点")) {
            teamNavigation.tick(world, assaultHome, "返回出生点", 1.0, true, null);
        } else {
            teamNavigation.patrol(world, assaultHome, 6, true);
        }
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
        if (AssaultMode.selected()) {
            if (phase == GamePhase.RUNNING) {
                teamNavigation.tickEdits(world);
                tickAssault(world, clock);
            }
            return;
        }
        if(phase==GamePhase.FLIGHT) {
            recoverIfStuck();
            if(clock%20==0 && getNavigation().isDone()) wander();
            return;
        }
        if (TeamDeathmatch.selected()) {
            teamNavigation.tickEdits(world);
            if (gun != null) {
                if (!tickGun(world, clock, false, false)) teamNavigation.patrol(world, blockPosition(), 10, false);
                return;
            }
            if (clock % 10 == 0) {
                gunTarget = world.getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(20),
                                e -> enemy(e) && !teamNavigation.ignores(e.getUUID()))
                        .stream().min(java.util.Comparator.comparingDouble(this::distanceToSqr)).orElse(null);
            }
            if (gunTarget != null && (!enemy(gunTarget) || teamNavigation.ignores(gunTarget.getUUID()))) gunTarget = null;
            setTarget(gunTarget);
            if (gunTarget != null) {
                getLookControl().setLookAt(gunTarget, 30, 30);
                if (distanceToSqr(gunTarget) <= 9 && hasLineOfSight(gunTarget)) {
                    teamNavigation.stop();
                    strike(gunTarget);
                } else teamNavigation.tick(world, gunTarget.blockPosition(), gunTarget.getUUID(), 1.2, false, null);
            } else teamNavigation.patrol(world, blockPosition(), 10, false);
            return;
        }
        teamNavigation.tickEdits(world);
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
                teamNavigation.stop();
                checkpoint = null;
                detourUntil = 0;
                state = State.COMBAT;
                strike(target);
                return;
            }
        }
        if (teamNavigation.isEditing()) {
            // 挖掘/垫脚逐 tick 执行期间暂停常规决策，避免被旧脱困逻辑打断。
            state = State.COMBAT;
            return;
        }
        if(outside) {
            if (teamNavigation.isActive()) teamNavigation.stop();
            setTarget(null);
            loot.cancel(this);
            recoverIfStuck();
            if(tickCount>=detourUntil && (state!=State.ZONE_RUN || clock%15==0)) walk(zone.liveCenterX(),zone.liveCenterZ(),1.2);
            state=State.ZONE_RUN;
            return;
        }
        if(target!=null) {
            // 经典/极寒追敌改走 BotNavigation；保留原速度与调用频率条件。
            if(tickCount>=detourUntil && (state!=State.COMBAT || clock%8==0 || getNavigation().isDone())) {
                teamNavigation.tickClassic(world, target.blockPosition(), target.getUUID(), 1.2);
            }
            state=State.COMBAT;
        } else {
            if (teamNavigation.isActive()) teamNavigation.stop();
            recoverIfStuck();
            if(state!=State.IDLE && state!=State.LOOTING) getNavigation().stop();
            state=tickCount>=detourUntil && loot.tick(this,world) ? State.LOOTING : State.IDLE;
            if(state==State.IDLE && clock%20==0 && getNavigation().isDone()) wander();
        }
    }
    @Override public boolean hurt(DamageSource source,float amount) {
        if (level().isClientSide) return false;
        try (var scope = com.paimeng.battleroyale.match.RoomManager.enter(this)) {
            if (AssaultMode.selected() && AssaultMode.blocksParticipantDamage(this, source)) return false;
            return GameManager.current().getPhase()==GamePhase.RUNNING && (source.getEntity()==null || !MatchTeamManager.current().isTeammate(getUUID(),source.getEntity().getUUID())) && super.hurt(source,amount);
        }
    }
    @Override public void die(DamageSource source) {
        if (level() instanceof ServerLevel level) {
            try (var scope = com.paimeng.battleroyale.match.RoomManager.enter(this)) {
                if (AssaultMode.interceptBotDeath(this, source, level)) return;
            }
            if (TeamDeathmatch.interceptBotDeath(this, source, level)) return;
        }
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
