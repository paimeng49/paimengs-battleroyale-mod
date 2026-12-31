package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.game.mode.AssaultMode;
import com.paimeng.battleroyale.map.GameMap.ObjectiveArea;
import com.paimeng.battleroyale.team.MatchTeamManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import java.util.*;

/** 每个 BotNavigation 独占一份。只传递短期敌情坐标，不在房间之间共享目标。 */
final class AssaultTactics {
    private final BattleRoyaleBot bot;
    private final BotNavigation nav;
    private final AssaultPath paths;
    private final BlockPos home;
    private final boolean attack, flank;
    private final int seat, depart;
    private LivingEntity target;
    private BlockPos waypoint, post, contact, hide, peek;
    private int contactUntil, callAt, switchAt, coverUntil, peekUntil, duckAt, healAt, healEnd, postAt;
    private int rotation, visible;
    private boolean inbound, spread;
    private BlockPos flankCorner;

    AssaultTactics(BattleRoyaleBot bot, BotNavigation nav, AssaultPath paths, BlockPos home) {
        this.bot=bot;
        this.nav=nav;
        this.paths=paths;
        this.home=home;
        attack=AssaultMode.team(bot)==AssaultMode.ATTACK;
        seat=MatchTeamManager.current().squadIndexOf(bot.getUUID())-1;
        flank=seat%2!=0;
        depart=bot.tickCount+(attack ? (flank ? 28 : 0)+random(10) : 0);
    }

    private int random(int bound) { return bot.getRandom().nextInt(bound); }

    void reroute() {
        rotation++;
        waypoint=post=hide=peek=null;
        inbound=false;
        coverUntil=peekUntil=0;
    }

    void alert(BlockPos p) {
        if (attack) return;
        if (contact==null || bot.tickCount>=contactUntil || contact.distSqr(p)>36) {
            postAt=Math.min(postAt,bot.tickCount+random(10));
        }
        contact=p;
        contactUntil=bot.tickCount+80;
    }

    private boolean foe(LivingEntity e) {
        return e!=null && e.level()==bot.level() && !e.isRemoved() && bot.enemy(e) && AssaultMode.isEnemy(bot,e);
    }

    private void scan(ServerLevel w, BotGun gun) {
        double range=gun==null ? 20 : gun.range();
        double best=Double.MAX_VALUE;
        target=null;
        visible=0;
        BlockPos noise=null;
        for (var e:w.getEntitiesOfClass(LivingEntity.class,bot.getBoundingBox().inflate(range),this::foe)) {
            double d=bot.distanceToSqr(e);
            if (!bot.hasLineOfSight(e)) {
                if (d<64 && (e.isSprinting() || e.swinging)) noise=e.blockPosition();
                continue;
            }
            if (d<225) visible++;
            if (d<best) { target=e; best=d; }
        }
        if (!attack && (target!=null || noise!=null)) {
            alert(target==null ? noise : target.blockPosition());
            if (bot.tickCount>=callAt) {
                callAt=bot.tickCount+40+random(16);
                for (var ally:w.getEntitiesOfClass(BattleRoyaleBot.class,bot.getBoundingBox().inflate(16),
                        b -> b!=bot && b.isAlive() && AssaultMode.team(b)==AssaultMode.DEFEND)) {
                    ally.teamNavigation.alert(contact);
                }
            }
        }
    }

    void tick(ServerLevel w, int clock, BotGun gun, ItemStack supplies) {
        ObjectiveArea area=bot.map.assaultObjective;
        if (area==null) return;
        int now=bot.tickCount;
        boolean followingRoute=attack && nav.hasAssaultRoute();
        if (gun!=null) gun.tick(bot.getMainHandItem());
        if (clock%10==0) scan(w,gun);
        if (!foe(target)) target=null;
        bot.setTarget(target);
        if (target!=null) bot.getLookControl().setLookAt(target,30,30);
        if (attack && area.contains(bot.blockPosition())) { nav.stop(); return; }
        if (healEnd>0) {
            if (bot.hurtTime>0 || supplies.isEmpty()) healEnd=0;
            else if (now>=healEnd) {
                supplies.shrink(1);
                bot.heal(6);
                healEnd=0;
            } else return;
        }
        if (bot.getHealth()<=bot.getMaxHealth()*.4 && now>=healAt && !supplies.isEmpty()) {
            if (target!=null && bot.hasLineOfSight(target)) {
                if (now>=coverUntil) duck(w,32);
                healAt=now+12;
            } else if (bot.hurtTime==0) {
                nav.stop();
                healEnd=now+32;
                healAt=now+140;
                return;
            }
        }
        if (now<coverUntil && hide!=null) { move(w,hide,1.19); return; }
        if (target!=null && bot.hasLineOfSight(target)) {
            double d=bot.distanceToSqr(target);
            if (attack && flank && !inbound && now>=switchAt && (visible>=2 || bot.hurtTime>0)) {
                switchAt=now+160;
                reroute();
                duck(w,28);
                if (hide!=null) { move(w,hide,1.2); return; }
            }
            if (d<=9 && bot.readyToStrike()) {
                bot.strike(target);
                duck(w,9+random(6));
            } else if (gun!=null && gun.fire(w,bot,target) && now>=duckAt) {
                duck(w,14+random(12));
            }
            if (now<coverUntil && hide!=null) { move(w,hide,1.16); return; }
            if (followingRoute && (gun!=null || d<=9 || !nav.ignores(target.getUUID()))) {
                // 只暂停当前点。近战人机追敌，追不动时先走路线；有枪的射击或找掩体。
                if (gun==null && d>9) {
                    nav.tick(w,target.blockPosition(),target.getUUID(),1.15,true,null);
                } else if (now<peekUntil && peek!=null && !bot.blockPosition().equals(peek)) {
                    move(w,peek,1.12);
                } else nav.stop();
                return;
            }
            if (!attack && gun==null && d>9 && !nav.ignores(target.getUUID())
                    && area.bounds().inflate(14).contains(target.position())) {
                nav.tick(w,target.blockPosition(),target.getUUID(),1.15,true,null);
                return;
            }
        }
        if (now<peekUntil && peek!=null && !bot.blockPosition().equals(peek)) { move(w,peek,1.12); return; }
        if (now<depart) return;
        if (followingRoute) {
            var step=nav.followAssaultRoute(w,area);
            if (step==BotNavigation.RouteStep.FOLLOWING) return;
            if (step==BotNavigation.RouteStep.COMPLETE) {
                // 已走过作者指定的集结点，不必再折返默认侧翼，从当前位置挑据点入口。
                spread=true;
                inbound=true;
                waypoint=entry(w,area,lane(area));
            }
        }
        if (attack) advance(w,area);
        else guard(w,area);
    }

    private void move(ServerLevel w, BlockPos p, double speed) {
        if (nav.ignores(p) || bot.blockPosition().equals(p)) { nav.stop(); return; }
        nav.tick(w,p,p,speed,true,null);
    }

    private boolean blocked(ServerLevel w, Vec3 from, Vec3 to) {
        return w.clip(new ClipContext(from,to,ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,bot)).getType()!=HitResult.Type.MISS;
    }

    private void duck(ServerLevel w, int duration) {
        int now=bot.tickCount;
        duckAt=now+duration+32+random(40);
        peek=bot.blockPosition();
        hide=null;
        Vec3 away=bot.position().subtract(target.position()).multiply(1,0,1).normalize();
        double best=-Double.MAX_VALUE;
        for (int i=0;i<12;i++) {
            double angle=i*Math.PI/6;
            int r=2+i%3;
            BlockPos p=paths.near(w,peek.offset((int)Math.round(r*Math.cos(angle)),0,(int)Math.round(r*Math.sin(angle))));
            if (p==null || nav.ignores(p) || Math.abs(p.getY()-peek.getY())>1) continue;
            Vec3 eye=Vec3.atBottomCenterOf(p).add(0,bot.getEyeHeight(),0);
            double retreat=eye.subtract(bot.getEyePosition()).dot(away);
            if (retreat<-.2) continue;
            double score=retreat+random(4)*.45+(blocked(w,target.getEyePosition(),eye)?9:0);
            if (score>best) { best=score; hide=p; }
        }
        coverUntil=hide==null ? now : now+duration;
        peekUntil=hide==null || duration>=28 ? now : coverUntil+12;
    }

    private Direction lane(ObjectiveArea area) {
        Vec3 c=area.bounds().getCenter();
        Direction front=Direction.getNearest((float)(home.getX()+.5-c.x),0,(float)(home.getZ()+.5-c.z));
        if (!front.getAxis().isHorizontal()) front=Direction.NORTH;
        int turns=rotation+(flank ? (seat%4==1 ? 1 : 3) : 0);
        for (int i=0;i<turns%4;i++) front=front.getClockWise();
        return front;
    }

    private BlockPos edge(ObjectiveArea a, Direction d) {
        var c=a.bounds().getCenter();
        return new BlockPos(d==Direction.WEST?a.minX():d==Direction.EAST?a.maxX():Mth.floor(c.x),
                Mth.clamp(bot.getBlockY(),a.minY(),a.maxY()),
                d==Direction.NORTH?a.minZ():d==Direction.SOUTH?a.maxZ():Mth.floor(c.z));
    }

    private void advance(ServerLevel w, ObjectiveArea a) {
        if (waypoint!=null && nav.ignores(waypoint)) reroute();
        Direction side=lane(a);
        // 侧翼先到据点外角，再沿侧边压进，避免斜穿正门的火力线。
        if (flank && !spread && rotation==0) {
            if (flankCorner==null) {
                Direction front=seat%4==1 ? side.getCounterClockWise() : side.getClockWise();
                BlockPos frontEdge=edge(a,front).relative(front,6);
                BlockPos sideEdge=edge(a,side).relative(side,6);
                BlockPos corner=side.getAxis()==Direction.Axis.X
                        ? new BlockPos(sideEdge.getX(),sideEdge.getY(),frontEdge.getZ())
                        : new BlockPos(frontEdge.getX(),sideEdge.getY(),sideEdge.getZ());
                flankCorner=w.hasChunkAt(corner) ? paths.near(w,corner) : corner;
            }
            if (flankCorner!=null && flankCorner.distSqr(bot.blockPosition())>4 && !nav.ignores(flankCorner)) {
                move(w,flankCorner,1.18);
                return;
            }
            spread=true;
        }
        if (!inbound && waypoint==null) {
            BlockPos staging=edge(a,side).relative(side,5+seat%3);
            waypoint=paths.near(w,staging);
            if (waypoint==null && !w.hasChunkAt(staging)) waypoint=staging;
        }
        if (!inbound && (waypoint==null || waypoint.distSqr(bot.blockPosition())<=4
                || !flank && a.bounds().inflate(3).contains(bot.position()))) {
            inbound=true;
            waypoint=entry(w,a,side);
        }
        if (waypoint!=null) nav.tick(w,waypoint,waypoint,1.12+.03*(seat%4),true,inbound?a:null);
    }

    // 入口内外都要有落脚点。墙上新开的缺口也参与评分，优先避开守方视线。
    private BlockPos entry(ServerLevel w, ObjectiveArea a, Direction preferred) {
        BlockPos chosen=edge(a,preferred);
        double best=Double.MAX_VALUE;
        var threats=w.getEntitiesOfClass(LivingEntity.class,bot.getBoundingBox().inflate(24),
                e -> e.isAlive() && AssaultMode.isEnemy(bot,e));
        for (Direction side:Direction.Plane.HORIZONTAL) {
            BlockPos mid=edge(a,side);
            int span=side.getAxis()==Direction.Axis.X ? a.maxZ()-a.minZ() : a.maxX()-a.minX();
            for (int i=0;i<=Math.min(16,span);i++) {
                int offset=span==0?0:(int)Math.round(i*span/(double)Math.min(16,span))-(span+1)/2;
                BlockPos p=paths.near(w,mid.relative(side.getAxis()==Direction.Axis.X?Direction.SOUTH:Direction.EAST,offset));
                if (p==null || !a.contains(p) || nav.ignores(p)) continue;
                BlockPos outside=paths.near(w,p.relative(side));
                if (outside==null || Math.abs(outside.getY()-p.getY())>1) continue;
                double score=Math.sqrt(p.distSqr(bot.blockPosition()))+(side==preferred?0:5)+random(3);
                for (var enemy:threats) {
                    if (p.distSqr(enemy.blockPosition())<25*25 && !blocked(w,enemy.getEyePosition(),Vec3.atCenterOf(p).add(0,1,0))) score+=14;
                }
                if (score<best) { best=score; chosen=p; }
            }
        }
        return chosen;
    }

    private void guard(ServerLevel w, ObjectiveArea a) {
        if (post==null || bot.tickCount>=postAt || nav.ignores(post)) {
            postAt=bot.tickCount+100+random(80);
            double best=-Double.MAX_VALUE;
            var allies=w.getEntitiesOfClass(BattleRoyaleBot.class,bot.getBoundingBox().inflate(22),
                    b -> b!=bot && AssaultMode.team(b)==AssaultMode.DEFEND);
            Direction side=Direction.NORTH;
            for (int i=0;i<(seat+rotation)%4;i++) side=side.getClockWise();
            BlockPos base=edge(a,side);
            post=base;
            for (int i=0;i<18;i++) {
                BlockPos p=paths.near(w,base.relative(side,random(6)).relative(side.getClockWise(),random(13)-6));
                if (p==null || nav.ignores(p)) continue;
                double score=Mth.clamp(p.getY()-base.getY(),-3,3)+random(4)*.3;
                for (Direction d:Direction.Plane.HORIZONTAL) {
                    BlockPos wall=p.relative(d);
                    if (w.hasChunkAt(wall) && !w.getBlockState(wall).getCollisionShape(w,wall).isEmpty()) { score+=3; break; }
                }
                for (var ally:allies) if (ally.blockPosition().distSqr(p)<10) score-=8;
                if (contact!=null && bot.tickCount<contactUntil) score-=Math.abs(Math.sqrt(contact.distSqr(p))-10)*.6;
                if (score>best) { best=score; post=p; }
            }
        }
        if (target==null && contact!=null && bot.tickCount<contactUntil) {
            bot.getLookControl().setLookAt(contact.getX()+.5,contact.getY()+1,contact.getZ()+.5);
        }
        move(w,post,1.04);
    }
}
