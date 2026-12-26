package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.event.GameStateChangedEvent;
import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.match.RoomManager;
import com.paimeng.battleroyale.network.MapEditorSyncPayload;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

public final class AssaultObjective {
    public static final ResourceLocation CHANNEL = new ResourceLocation("battleroyale", "assault_objective");
    public static final double RENDER_RANGE = 64;

    public static void register() {
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, entity) -> !protects(level, pos));
    }

    public static GameMap.ObjectiveArea at(Level level) {
        if (!(level instanceof ServerLevel)) return null;
        var room = RoomManager.at(level.dimension());
        return room != null && room.mode() instanceof AssaultMode
                && room.phase() != GamePhase.RESETTING && room.state == com.paimeng.battleroyale.match.MatchRoom.State.READY
                ? room.map.assaultObjective : null;
    }

    public static boolean protects(Level level, BlockPos pos) {
        var area = at(level);
        return area != null && area.contains(pos);
    }

    private record Snapshot(GameMap.ObjectiveArea area, int side) {}
    private static final java.util.Map<ServerPlayer, Snapshot> sent = new java.util.WeakHashMap<>();

    public static void send(ServerPlayer player) {
        RoomManager.run(player, () -> send(player, RoomManager.owns(player) ? at(player.level()) : null));
    }

    public static void refresh(net.minecraft.server.MinecraftServer server, java.util.Set<java.util.UUID> members) {
        var room = RoomManager.current();
        if (!(room.mode() instanceof AssaultMode)) return;
        for (var id : members) {
            var p = server.getPlayerList().getPlayer(id);
            if (p != null && p.level().dimension() == room.dimension && RoomManager.owns(p)) {
                var area = at(p.level());
                if (!new Snapshot(area, AssaultMode.team(p)).equals(sent.get(p))) send(p, area);
            }
        }
    }

    private static void send(ServerPlayer player, GameMap.ObjectiveArea area) {
        if (!ServerPlayNetworking.canSend(player, CHANNEL)) return;
        var buf = PacketByteBufs.create();
        buf.writeResourceLocation(player.level().dimension().location());
        MapEditorSyncPayload.writeObjective(buf, area);
        int side = area == null ? 0 : AssaultMode.team(player);
        buf.writeByte(side);
        sent.put(player, new Snapshot(area, side));
        ServerPlayNetworking.send(player, CHANNEL, buf);
    }

    public static void onPhaseChanged(GameStateChangedEvent event) {
        if (!AssaultMode.selected() || event.to() != GamePhase.RESETTING) return;
        for (var player : RoomManager.players(event.server())) send(player, null);
    }

    private AssaultObjective() {}
}
