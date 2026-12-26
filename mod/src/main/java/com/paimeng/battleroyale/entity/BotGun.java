package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.FlightManager;
import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.game.WarmupManager;
import com.paimeng.battleroyale.game.mode.AssaultMode;
import com.paimeng.battleroyale.game.mode.TeamDeathmatch;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.team.MatchTeamManager;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.EnumMap;

/** 只读取已由配装或终端构造好的枪。每次出生都复制一份，不调用玩家枪械操作接口。 */
public final class BotGun {
    private static final ResourceKey<DamageType> BOT_SHOT = ResourceKey.create(Registries.DAMAGE_TYPE,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "bot_shot"));
    private static final float PISTOL_DAMAGE = 5.0f;
    private static final float RIFLE_DAMAGE = 3.5f;
    private static final float ASSAULT_RIFLE_DAMAGE_TO_PLAYER = 7.0f;

    private enum Failure { ROOM, TARGET, TEAM, PROTECTED, BLOCKED, MISS, NO_DAMAGE_TYPE, HURT_REJECTED }

    private static final class HitDiagnostics {
        final EnumMap<Failure, Long> nextLog = new EnumMap<>(Failure.class);
    }

    private final int capacity;
    private int currentAmmo, reloadingTicks, fireCooldown;
    private final boolean pistol;
    private final SoundEvent shot;

    int range() { return pistol ? 20 : 28; }

    // 枪包只在客户端提供声音、没有注册服务端事件时使用原版音效。
    private static SoundEvent sound(ResourceLocation id) {
        for (String name : new String[]{id.getPath() + ".shoot", "gun." + id.getPath() + ".shoot", id.getPath() + "_shoot"}) {
            var event = BuiltInRegistries.SOUND_EVENT.getOptional(new ResourceLocation(id.getNamespace(), name));
            if (event.isPresent()) return event.get();
        }
        return SoundEvents.FIREWORK_ROCKET_BLAST;
    }

    void tick(ItemStack held) {
        if (fireCooldown > 0) fireCooldown--;
        if (reloadingTicks > 0 && --reloadingTicks == 0) {
            currentAmmo = capacity;
            held.getOrCreateTag().putInt("GunCurrentAmmoCount", currentAmmo);
        }
    }

    boolean fire(ServerLevel world, BattleRoyaleBot bot, LivingEntity target) {
        if (reloadingTicks > 0 || currentAmmo <= 0 || fireCooldown > 0) return false;
        var room = RoomManager.current();
        boolean assault = AssaultMode.selected();
        if (bot.level() != world || target.level() != world || RoomManager.at(world.dimension()) != room
                || room.phase() != GamePhase.RUNNING || (!assault && !TeamDeathmatch.selected())) {
            return failed(world, bot, target, Failure.ROOM, "不在同一个进行中的射击房间");
        }
        var teams = MatchTeamManager.current();
        var targetId = target.getUUID();
        if (target == bot || !bot.isAlive() || !target.isAlive() || target.isRemoved() || target.isSpectator()
                || !(target instanceof ServerPlayer || target instanceof BattleRoyaleBot)
                || (target instanceof ServerPlayer player && (player.isCreative() || !RoomManager.owns(player)))
                || !teams.isAssigned(bot.getUUID()) || !teams.isAssigned(targetId)
                || teams.wasEliminatedThisMatch(bot.getUUID()) || teams.wasEliminatedThisMatch(targetId)) {
            return failed(world, bot, target, Failure.TARGET, "射手或目标不是有效存活参赛者");
        }
        if (teams.isTeammate(bot.getUUID(), targetId)) {
            return failed(world, bot, target, Failure.TEAM, "同队");
        }
        if (assault && (!AssaultMode.isEnemy(bot, target) || !AssaultMode.isEnemy(target, bot))) {
            return failed(world, bot, target, Failure.TARGET, "不属于双方的有效作战名单");
        }
        if (target instanceof ServerPlayer && (WarmupManager.current().isInvincible(targetId)
                || FlightManager.current().isInvincible(targetId))) {
            return failed(world, bot, target, Failure.PROTECTED, "目标处于热身或航线保护");
        }
        var from = bot.getEyePosition();
        var to = target.getBoundingBox().getCenter();
        double distance = bot.distanceTo(target);
        if (distance > range() || world.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, bot)).getType() != HitResult.Type.MISS) {
            return failed(world, bot, target, Failure.BLOCKED, "超出射程或被方块挡住");
        }
        // 不穿过挡在枪口与目标之间的单位，也不把伤害转移给它们。
        for (var other : world.getEntitiesOfClass(LivingEntity.class, new AABB(from, to).inflate(.1),
                e -> e != bot && e != target && e.isAlive() && !e.isSpectator())) {
            if (other.getBoundingBox().clip(from, to).isPresent()) {
                return failed(world, bot, target, Failure.BLOCKED, "弹道被其他单位挡住");
            }
        }
        var rng = bot.getRandom();
        fireCooldown = pistol ? 12 + rng.nextInt(9) : 3 + rng.nextInt(4);
        bot.getMainHandItem().getOrCreateTag().putInt("GunCurrentAmmoCount", --currentAmmo);
        if (currentAmmo == 0) reloadingTicks = 40 + rng.nextInt(21);
        bot.swing(InteractionHand.MAIN_HAND);
        effects(world, bot, from.add(to.subtract(from).normalize().scale(.65)));
        double chance = (pistol ? .76 : .66) - .39 * distance / range();
        if (rng.nextDouble() < chance) {
            hit(world, bot, target);
        } else {
            failed(world, bot, target, Failure.MISS, "命中概率判定未通过");
        }
        return true;
    }

    private void hit(ServerLevel world, BattleRoyaleBot bot, LivingEntity target) {
        var types = world.registryAccess().registryOrThrow(Registries.DAMAGE_TYPE);
        var type = types.getHolder(BOT_SHOT);
        if (type.isEmpty()) {
            failed(world, bot, target, Failure.NO_DAMAGE_TYPE, "缺少 battleroyale:bot_shot 伤害类型");
            return;
        }
        // 不走原版的难度缩放，避免和平模式归零；仍将射手交给原有淘汰结算。
        var source = new DamageSource(type.get(), bot);
        float damage = pistol ? PISTOL_DAMAGE : RIFLE_DAMAGE;
        if (target instanceof ServerPlayer) {
            if (AssaultMode.selected()) {
                damage = pistol ? PISTOL_DAMAGE : ASSAULT_RIFLE_DAMAGE_TO_PLAYER;
            } else {
                damage = switch (world.getDifficulty()) {
                    case EASY -> Math.min(damage / 2f + 1f, damage);
                    case HARD -> damage * 1.5f;
                    default -> damage;
                };
            }
        }
        int cooldown = target.invulnerableTime;
        if (!target.hurt(source, damage)) {
            String reason;
            if (TeamDeathmatch.blocksDamage(target, source)) reason = "团队竞技重生或入场保护";
            else if (target.isInvulnerableTo(source)) reason = "目标当前免疫该伤害";
            else if (cooldown > 10 && !source.is(DamageTypeTags.BYPASSES_COOLDOWN)) reason = "受击冷却未被绕过";
            else reason = "盾牌、原版入服保护或其他伤害拦截";
            failed(world, bot, target, Failure.HURT_REJECTED, "hurt 返回 false：" + reason
                    + "，受击冷却=" + cooldown + "，绕过冷却=" + source.is(DamageTypeTags.BYPASSES_COOLDOWN));
        }
    }

    private static boolean failed(ServerLevel world, BattleRoyaleBot bot, LivingEntity target,
                                  Failure failure, String reason) {
        // 全房间同一种原因最多每十秒记一次，避免大量人机同时刷屏。
        boolean debug = failure == Failure.BLOCKED || failure == Failure.MISS;
        var logger = BattleRoyaleMod.LOGGER;
        if (debug && !logger.isDebugEnabled()) return false;
        var times = RoomManager.service(HitDiagnostics.class, HitDiagnostics::new).nextLog;
        long now = world.getGameTime();
        if (now < times.getOrDefault(failure, Long.MIN_VALUE)) return false;
        times.put(failure, now + 200);
        String format = "[BR-BOT-SHOT] 房间={} 维度={} 难度={} 射手={} 目标={} 存活={} 旁观={} 原因={}";
        Object[] args = {RoomManager.current().roomId, world.dimension().location(), world.getDifficulty(),
                bot.getName().getString(), target.getName().getString(), target.isAlive(), target.isSpectator(), reason};
        if (debug) logger.debug(format, args);
        else logger.info(format, args);
        return false;
    }

    private void effects(ServerLevel world, BattleRoyaleBot bot, Vec3 muzzle) {
        var packet = new ClientboundSoundPacket(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(shot),
                SoundSource.HOSTILE, muzzle.x, muzzle.y, muzzle.z, .65f, 1.05f + bot.getRandom().nextFloat() * .15f,
                bot.getRandom().nextLong());
        for (var player : world.players()) {
            if (player.distanceToSqr(bot) > 64 * 64) continue;
            player.connection.send(packet);
            world.sendParticles(player, ParticleTypes.CRIT, true, muzzle.x, muzzle.y, muzzle.z, 3, .04, .04, .04, .025);
        }
    }

    public static boolean usable(ItemStack stack) {
        var tag = stack.getTag();
        return !stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace().equals("tacz")
                && tag != null && !tag.getString("GunFireMode").isBlank()
                && ResourceLocation.tryParse(tag.getString("GunId")) != null
                && tag.getInt("GunCurrentAmmoCount") > 0;
    }

    BotGun(ItemStack held) {
        var tag = held.getOrCreateTag();
        var id = new ResourceLocation(tag.getString("GunId"));
        shot = sound(id);
        capacity = currentAmmo = tag.getInt("GunCurrentAmmoCount");
        String path = id.getPath();
        // 自定义枪包没有统一的分类标签，未识别的短弹匣半自动枪使用较慢的节奏。
        pistol = path.matches(".*(glock|pistol|m1911|deagle|revolver|beretta|p320|usp|cz75|p226|1911|python).*")
                || (capacity <= 12 && tag.getString("GunFireMode").equalsIgnoreCase("SEMI"));
    }
}
