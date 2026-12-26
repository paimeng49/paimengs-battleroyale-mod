package com.paimeng.battleroyale.game;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.map.GameWorldManager;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.levelgen.Heightmap;
import java.util.*;

public final class FrozenMode {
    public static final ResourceLocation SYNC = new ResourceLocation("battleroyale", "weather");
    /** 存活计算体温下限：触底即判严重失温冻伤，不再往 0 / 负数掉。 */
    public static final float MIN_TEMP = 10.0f;
    /** 体温上限（回温封顶）。 */
    public static final float MAX_TEMP = 36.5f;
    private enum Weather { CLEAR, BLIZZARD }
    private static final Map<ServerLevel,FrozenMode> rounds = new HashMap<>();
    private final Map<UUID,Float> bodyTemperature = new HashMap<>();
    private final int duration;
    private final int clearDuration;
    private int storms, nextSecond, remaining;
    private boolean warned;
    private Weather weather = Weather.CLEAR;

    private FrozenMode(GameMap map, int now) {
        duration = map.blizzardDurationSeconds;
        clearDuration = Math.max(30, Math.min(600, map.clearWeatherDurationSeconds));
        storms = map.blizzardCount;
        remaining = clearDuration;
        nextSecond = now + 20;
    }

    public static boolean enabled(ServerLevel level) {
        if (!GameWorldManager.isGameWorld(level.dimension())) return false;
        GameMap map = GameWorldManager.mapForWorld(level.dimension());
        return map != null && map.enableFrozenMode;
    }

    public static boolean snowing(ServerLevel world) {
        FrozenMode mode = rounds.get(world);
        return mode != null && mode.weather == Weather.BLIZZARD;
    }

    private void applyWeather(ServerLevel world, Weather next) {
        weather = next;
        boolean snow = next == Weather.BLIZZARD;
        if (snow) world.setWeatherParameters(0, duration * 20, true, false);
        else world.setWeatherParameters(6000, 0, false, false);
        world.setRainLevel(snow ? 1f : 0f);
        world.setThunderLevel(0f);
    }

    public static void start(MinecraftServer server) {
        stop(server);
        for (ServerLevel world : RoomManager.levels(server)) {
            if (!enabled(world)) continue;
            FrozenMode mode = new FrozenMode(GameWorldManager.mapForWorld(world.dimension()), server.getTickCount());
            rounds.put(world, mode);
            mode.applyWeather(world, Weather.CLEAR);
            for (ServerPlayer p : world.players()) mode.send(p, false);
        }
    }

    public static void stop(MinecraftServer server) {
        rounds.forEach((world, mode) -> {
            if (!RoomManager.includes(world)) return;
            mode.applyWeather(world, Weather.CLEAR);
            for (ServerPlayer p : world.players()) mode.send(p, true);
        });
        rounds.keySet().removeIf(RoomManager::includes);
    }

    public static void tick(MinecraftServer server) {
        rounds.forEach((world, mode) -> {
            if (!RoomManager.includes(world)) return;
            if (server.getTickCount() >= mode.nextSecond) {
                mode.nextSecond += 20;
                mode.second(world);
            }
        });
    }

    private int pigTimer;
    private void spawnPigs(ServerLevel world) {
        var zone = com.paimeng.battleroyale.zone.ZoneManager.current().runtimeAt(world.dimension());
        if (zone == null || world.players().isEmpty()) return;
        var circle = zone.snapshot();
        double cx = circle.whiteCenterX(), cz = circle.whiteCenterZ(), radius = circle.whiteRadius();
        if (!circle.active() || radius <= 0 || !Double.isFinite(cx + cz + radius)) return;
        var rng = world.random;
        int target = 2 + rng.nextInt(2), spawned = 0, loads = 0;
        Set<net.minecraft.core.BlockPos> used = new HashSet<>();
        for (int i = 0; i < 96 && spawned < target; i++) {
            double a = rng.nextDouble() * Math.PI * 2, r = radius * Math.sqrt(rng.nextDouble());
            var column = net.minecraft.core.BlockPos.containing(cx + r * Math.cos(a), 0, cz + r * Math.sin(a));
            double x = column.getX() + .5, z = column.getZ() + .5;
            if (Math.hypot(x - cx, z - cz) > radius || !world.getWorldBorder().isWithinBounds(column)
                    || used.contains(column)) continue;
            // 优先使用已加载地形，大圈无人区也允许有限次加载。
            if (!world.hasChunkAt(column)) {
                if (i < 64 || loads >= 6) continue;
                world.getChunkAt(column);
                loads++;
            }
            used.add(column);
            var pos = world.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
            if (pos.getY() <= world.getMinBuildHeight() || pos.getY() + 1 >= world.getMaxBuildHeight()) continue;
            if (world.getBlockState(pos).is(net.minecraft.world.level.block.Blocks.SNOW)) pos = pos.above();
            var floor = world.getBlockState(pos.below());
            boolean snow = floor.is(net.minecraft.world.level.block.Blocks.SNOW);
            var support = snow ? pos.below(2) : pos.below();
            if (!world.getBlockState(support).isFaceSturdy(world, support, net.minecraft.core.Direction.UP)
                    || !floor.getFluidState().isEmpty() || floor.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
                    || floor.is(net.minecraft.world.level.block.Blocks.POWDER_SNOW)
                    || !world.isEmptyBlock(pos) || !world.isEmptyBlock(pos.above())) continue;
            var pig = new net.minecraft.world.entity.animal.Pig(net.minecraft.world.entity.EntityType.PIG, world);
            pig.moveTo(x, pos.getY(), z, rng.nextFloat() * 360, 0);
            if (!world.noCollision(pig) || !world.getEntities(pig, pig.getBoundingBox()).isEmpty()) continue;
            var data = new net.minecraft.nbt.CompoundTag();
            pig.addAdditionalSaveData(data);
            data.putString("DeathLootTable", "battleroyale:entities/frozen_pig");
            pig.readAdditionalSaveData(data);
            if (world.addFreshEntity(pig)) spawned++;
        }
        if (spawned > 0) for (ServerPlayer player : world.players()) {
            player.sendSystemMessage(Component.literal("野外似乎出现了一些动物，击杀它们可以获得烤肉食材。"));
        }
    }

    private void second(ServerLevel world) {
        if (GameManager.current().getPhase() == GamePhase.RUNNING && ++pigTimer >= 60) {
            pigTimer = 0;
            spawnPigs(world);
        }
        boolean elapsedStorm = weather == Weather.BLIZZARD;
        if (remaining > 0 && --remaining == 0) {
            if (elapsedStorm) {
                applyWeather(world, Weather.CLEAR);
                remaining = --storms > 0 ? clearDuration : -1;
                warned = false;
            } else {
                applyWeather(world, Weather.BLIZZARD);
                remaining = duration;
            }
        }
        // 预警：进入晴天阶段后剩余 ≤60 秒时播报一次；晴天不足 60 秒则进段立即预警。
        boolean warnNow = weather == Weather.CLEAR && remaining > 0 && !warned && remaining <= Math.min(60, clearDuration);
        if (warnNow) warned = true;
        int leadSeconds = Math.min(60, remaining);
        for (ServerPlayer player : List.copyOf(world.players())) {
            if (!elapsedStorm && weather == Weather.BLIZZARD)
                player.sendSystemMessage(Component.literal("极寒风暴来袭，请尽快生火取暖！"));
            if (warnNow)
                player.sendSystemMessage(Component.literal(leadSeconds == 60
                        ? "极寒风暴将在 1 分钟后降临，请提前生火！"
                        : "极寒风暴将在 " + leadSeconds + " 秒后降临，请提前生火！"));
            if (participant(player)) updateTemperature(player, world, elapsedStorm);
            if (player.level() == world) send(player, false);
        }
    }

    private boolean participant(ServerPlayer p) {
        return p.isAlive() && !p.isSpectator() && GameManager.current().isJoined(p.getGameProfile().getName())
                && !DownedManager.current().isEliminated(p.getUUID());
    }

    public static boolean tracksTemperature(ServerPlayer p) {
        FrozenMode mode = rounds.get(p.serverLevel());
        return mode != null && RoomManager.call(p, () -> mode.participant(p));
    }

    public static void warm(ServerPlayer p, float amount, String source) {
        if (!tracksTemperature(p)) return;
        FrozenMode mode = rounds.get(p.serverLevel());
        float before = mode.bodyTemperature.getOrDefault(p.getUUID(), 36.5f);
        float after = Math.min(36.5f, before + amount);
        mode.bodyTemperature.put(p.getUUID(), after);
        mode.send(p, false);
        String message = after == before ? "体温已达上限 36.5℃" :
                String.format(Locale.ROOT, "回温 +%.1f℃  当前体温 %.1f℃", after - before, after);
        p.displayClientMessage(Component.literal(source + " · " + message).withStyle(net.minecraft.ChatFormatting.GOLD), true);
    }

    private void updateTemperature(ServerPlayer p, ServerLevel world, boolean storm) {
        var id = p.getUUID();
        // 倒地后立刻停降：体温锁死在倒地时的当前值（或 10.0℃），不再掉到负数。
        if (DownedManager.current().isDowned(id)) {
            bodyTemperature.merge(id, MIN_TEMP, Math::max);
            return;
        }
        float t = bodyTemperature.getOrDefault(id, MAX_TEMP);
        if ((storm || t < MAX_TEMP) && FuelCampfire.warms(world, p.blockPosition())) t = Math.min(MAX_TEMP, t + 1f);
        else if (storm) t = Math.max(MIN_TEMP, t - .5f);
        bodyTemperature.put(id, t);
        if (t <= MIN_TEMP) {
            // 严重失温冻伤：致命低温伤害直接走正常倒地 / 淘汰管线
            // （ALLOW_DEATH → DownedManager：有队友倒地、无队友淘汰），
            // 伤害量远超金苹果吸收与回血上限，硬扛不掉血不可能。
            hurtCold(p, world, 10000f);
        } else if (t < 30f) {
            hurtCold(p, world, 1f);
        }
    }

    /** 失温伤害结算：每秒独立判定，不吃其他伤害的无敌帧，也不额外制造无敌帧。 */
    private void hurtCold(ServerPlayer p, ServerLevel world, float amount) {
        var source = new net.minecraft.world.damagesource.DamageSource(world.registryAccess()
                .registryOrThrow(net.minecraft.core.registries.Registries.DAMAGE_TYPE).getHolderOrThrow(COLD));
        int previous = p.invulnerableTime;
        p.invulnerableTime = 0;
        try {
            p.hurt(source, amount);
        } finally {
            p.invulnerableTime = previous;
        }
    }

    public static boolean isColdDamage(net.minecraft.world.damagesource.DamageSource source) {
        return source != null && source.is(COLD);
    }

    public static final net.minecraft.resources.ResourceKey<net.minecraft.world.damagesource.DamageType> COLD =
            net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DAMAGE_TYPE,
                    new ResourceLocation("battleroyale", "hypothermia"));

    private void send(ServerPlayer p, boolean clear) {
        var buf = PacketByteBufs.create();
        buf.writeResourceLocation(p.level().dimension().location());
        buf.writeBoolean(weather == Weather.BLIZZARD);
        buf.writeInt(clear ? -2 : remaining);
        buf.writeFloat(participant(p) ? bodyTemperature.getOrDefault(p.getUUID(), 36.5f) : -1f);
        ServerPlayNetworking.send(p, SYNC, buf);
    }
}
