package com.paimeng.battleroyale.network;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.mode.BattleModeRegistry;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.map.GameMap;
import com.paimeng.battleroyale.map.MapManager;
import com.paimeng.battleroyale.match.MatchRoom;
import com.paimeng.battleroyale.match.RoomManager;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 公开列表只发加入所需摘要，不复用管理员列表中的存档路径、物资点等编辑数据。 */
public final class MatchBeaconSync {
    public static final ResourceLocation OPEN = new ResourceLocation(BattleRoyaleMod.MOD_ID, "match_beacon_open");
    public static final ResourceLocation REFRESH = new ResourceLocation(BattleRoyaleMod.MOD_ID, "match_beacon_refresh");
    public static final ResourceLocation LIST = new ResourceLocation(BattleRoyaleMod.MOD_ID, "match_beacon_list");
    private static final int MAX_ROWS = 512;

    public record Row(String id, String mapName, String mode, String modeName, String phase,
                      int players, int capacity, String reason) {
        public boolean available() { return reason.isEmpty(); }
    }
    public record Snapshot(boolean open, boolean leader, List<Row> rooms, List<Row> maps) {}

    private MatchBeaconSync() {}

    public static void registerServer() {
        // 不走原版放置/编辑权限；服务端仍校验玩家确实站在该信标旁。
        ServerPlayNetworking.registerGlobalReceiver(OPEN, (server, player, handler, buf, response) -> {
            if (buf.readableBytes() != Long.BYTES) return;
            var pos = buf.readBlockPos();
            server.execute(() -> {
                if (server.getPlayerList().getPlayer(player.getUUID()) != player || !player.isAlive()) return;
                var level = player.serverLevel();
                if (player.getEyePosition().distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 36.0
                        || !level.hasChunkAt(pos) || !level.getBlockState(pos).is(ModItems.MATCH_BEACON_BLOCK)) return;
                send(player, true);
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(REFRESH, (server, player, handler, buf, response) -> {
            if (buf.isReadable()) return;
            server.execute(() -> {
                if (server.getPlayerList().getPlayer(player.getUUID()) == player) send(player, false);
            });
        });
    }

    public static void send(ServerPlayer player, boolean open) {
        if (!ServerPlayNetworking.canSend(player, LIST)) return;
        var buf = PacketByteBufs.create();
        buf.writeBoolean(open);
        boolean leader = RoomManager.canSeePublicList(player);
        buf.writeBoolean(leader);
        var rooms = leader ? RoomManager.all().stream()
                .filter(r -> r.roomId.length() <= 200 && RoomManager.publicMap(MapManager.INSTANCE.getMap(r.mapId)))
                .limit(MAX_ROWS).toList() : List.<MatchRoom>of();
        buf.writeVarInt(rooms.size());
        for (var room : rooms) {
            String phase = (room.state == MatchRoom.State.READY
                    ? room.phase().name() : room.state.name()).toLowerCase(Locale.ROOT);
            writeRow(buf, room.roomId, room.map.displayName, room.map.effectiveModeId(), phase,
                    room.game().getPlayerCount(), room.map.getMaxPlayers(), RoomManager.roomAvailability(player, room));
        }
        var maps = leader ? MapManager.INSTANCE.listMaps().stream().filter(RoomManager::publicMap)
                .filter(map -> map.mapId.length() <= 200).limit(MAX_ROWS).toList() : List.<GameMap>of();
        buf.writeVarInt(maps.size());
        for (var map : maps) {
            writeRow(buf, map.mapId, map.displayName, map.effectiveModeId(), "", 0, 0,
                    RoomManager.mapAvailability(player, map));
        }
        ServerPlayNetworking.send(player, LIST, buf);
    }

    private static void writeRow(FriendlyByteBuf buf, String id, String name, String mode, String phase,
                                 int players, int capacity, String reason) {
        var handler = BattleModeRegistry.find(mode);
        buf.writeUtf(id, 200);
        writeText(buf, name, 128);
        writeText(buf, mode, 64);
        writeText(buf, handler == null ? mode : handler.displayName(), 64);
        buf.writeUtf(phase, 16);
        buf.writeVarInt(players);
        buf.writeVarInt(capacity);
        writeText(buf, reason, 160);
    }

    private static void writeText(FriendlyByteBuf buf, String value, int limit) {
        buf.writeUtf(MapEditorSyncPayload.clipForWire(value, limit), limit);
    }

    public static Snapshot read(FriendlyByteBuf buf) {
        return new Snapshot(buf.readBoolean(), buf.readBoolean(), readRows(buf), readRows(buf));
    }

    private static List<Row> readRows(FriendlyByteBuf buf) {
        int size = buf.readVarInt();
        if (size < 0 || size > MAX_ROWS) throw new IllegalArgumentException("无效的开赛信标列表长度");
        var rows = new ArrayList<Row>(size);
        for (int i = 0; i < size; i++) {
            rows.add(new Row(buf.readUtf(200), buf.readUtf(128), buf.readUtf(64), buf.readUtf(64),
                    buf.readUtf(16), buf.readVarInt(), buf.readVarInt(), buf.readUtf(160)));
        }
        return List.copyOf(rows);
    }
}
