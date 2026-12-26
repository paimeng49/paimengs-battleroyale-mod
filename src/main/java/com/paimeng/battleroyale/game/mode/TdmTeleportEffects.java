package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.event.GameStateChangedEvent;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.team.MatchTeam;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 临时播放通知，不在比赛世界里放实体或方块。 */
public final class TdmTeleportEffects {
    public static final ResourceLocation CHANNEL = new ResourceLocation("battleroyale", "tdm_teleport_effect");
    public static final int RANGE = 40;
    public static final int MAX_ACTIVE = 12;
    private record Slot(BlockPos pos, int kind) {}
    private record Playback(int expires, Set<UUID> viewers) {}
    private static final class State {
        final Map<Slot, Playback> active = new HashMap<>();
    }

    private TdmTeleportEffects() {}

    public static void spawnDeathTeleportEffect(ServerPlayer player, MatchTeam team) {
        play(player, team, false);
    }

    public static void spawnRespawnTeleportEffect(ServerPlayer player, MatchTeam team) {
        play(player, team, true);
    }

    public static int duration(int kind) {
        return kind >= 3 ? 40 : 20;
    }

    private static void play(ServerPlayer player, MatchTeam team, boolean respawn) {
        var room = RoomManager.current();
        var level = player.serverLevel();
        int side = team.getTeamNumber();
        if (!(room.mode() instanceof TeamDeathmatch) || room.phase() != GamePhase.RUNNING
                || level.dimension() != room.dimension || (side != 1 && side != 2)) return;
        int kind = side + (respawn ? 2 : 0);
        int now = level.getServer().getTickCount();
        var active = RoomManager.service(State.class, State::new).active;
        active.values().removeIf(playback -> playback.expires() <= now);
        Slot slot = new Slot(player.blockPosition(), kind);
        if (active.size() >= MAX_ACTIVE || active.containsKey(slot)) return;
        var pos = player.position();
        Set<UUID> viewers = new HashSet<>();
        for (var viewer : level.players()) {
            if (viewer.distanceToSqr(pos) > RANGE * RANGE || !ServerPlayNetworking.canSend(viewer, CHANNEL)) continue;
            var buf = PacketByteBufs.create();
            buf.writeResourceLocation(level.dimension().location());
            buf.writeByte(kind);
            buf.writeDouble(pos.x).writeDouble(pos.y).writeDouble(pos.z);
            ServerPlayNetworking.send(viewer, CHANNEL, buf);
            viewers.add(viewer.getUUID());
        }
        if (!viewers.isEmpty()) active.put(slot, new Playback(now + duration(kind), viewers));
    }

    public static void onPhaseChanged(GameStateChangedEvent event) {
        if (event.to() != GamePhase.RESETTING || !TeamDeathmatch.selected()) return;
        var room = RoomManager.current();
        var active = RoomManager.service(State.class, State::new).active;
        Set<UUID> viewers = new HashSet<>();
        for (var playback : active.values()) viewers.addAll(playback.viewers());
        active.clear();
        for (UUID id : viewers) {
            var player = event.server().getPlayerList().getPlayer(id);
            if (player == null || player.level().dimension() != room.dimension
                    || !ServerPlayNetworking.canSend(player, CHANNEL)) continue;
            var buf = PacketByteBufs.create();
            buf.writeResourceLocation(room.dimension.location());
            buf.writeByte(0);
            ServerPlayNetworking.send(player, CHANNEL, buf);
        }
    }
}
