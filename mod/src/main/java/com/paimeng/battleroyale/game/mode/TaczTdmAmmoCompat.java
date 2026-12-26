package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.GamePhase;
import com.paimeng.battleroyale.match.RoomManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import java.util.*;

public final class TaczTdmAmmoCompat {
    public static final ResourceLocation CHANNEL = new ResourceLocation("battleroyale", "tdm_tacz_ammo");
    private static final Map<UUID, ResourceLocation> ACTIVE = new HashMap<>();
    private static volatile ResourceLocation clientDimension;
    private static volatile boolean hookApplied;
    private static boolean warned;

    private TaczTdmAmmoCompat() {}
    public static void hookApplied() { hookApplied = true; }
    public static void clientState(ResourceLocation dimension) { clientDimension = dimension; }

    public static boolean active(LivingEntity entity) {
        if (entity == null || entity.level() == null || !entity.isAlive() || entity.isSpectator()) return false;
        if (entity instanceof ServerPlayer player) {
            var room = RoomManager.at(player.level().dimension());
            return room != null && room.phase() == GamePhase.RUNNING
                    && (room.mode() instanceof TeamDeathmatch || room.mode() instanceof AssaultMode)
                    && RoomManager.with(room, () -> RoomManager.owns(player)
                            && (!(room.mode() instanceof AssaultMode) || AssaultMode.isCombatant(player)))
                    && room.game().isJoined(player.getGameProfile().getName());
        }
        return entity.level().isClientSide && entity instanceof net.minecraft.world.entity.player.Player player
                && player.isLocalPlayer() && entity.level().dimension().location().equals(clientDimension);
    }

    public static void fillMagazine(ServerPlayer player, ItemStack gunStack) {
        try {
            var gun = gunStack.getItem();
            var id = gun.getClass().getMethod("getGunId", ItemStack.class).invoke(gun, gunStack);
            var api = Class.forName("com.tacz.guns.api.TimelessAPI");
            var index = ((Optional<?>) api.getMethod("getCommonGunIndex", ResourceLocation.class)
                    .invoke(null, id)).orElse(null);
            if (index == null) return;
            var data = index.getClass().getMethod("getGunData").invoke(index);
            var gunDataType = Class.forName("com.tacz.guns.resource.pojo.data.gun.GunData");
            var attachments = Class.forName("com.tacz.guns.util.AttachmentDataUtils");
            int capacity = (int) attachments.getMethod("getAmmoCountWithAttachment", ItemStack.class, gunDataType)
                    .invoke(null, gunStack, data);
            if (capacity <= 0) return;
            gun.getClass().getMethod("setCurrentAmmoCount", ItemStack.class, int.class)
                    .invoke(gun, gunStack, capacity);
            player.getInventory().setChanged();
            player.containerMenu.broadcastChanges();
        } catch (ReflectiveOperationException | LinkageError e) {
            if (!warned) {
                warned = true;
                BattleRoyaleMod.LOGGER.warn("[BR-TDM-AMMO] 无法按 TACZ 枪械数据补满弹匣", e);
            }
        }
    }

    public static void register() {
        if (!FabricLoader.getInstance().isModLoaded("tacz")) return;
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> ACTIVE.remove(handler.player.getUUID()));
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (!ServerPlayNetworking.canSend(player, CHANNEL)) continue;
                boolean wanted = active(player);
                if (wanted && !hookApplied && !warned) {
                    warned = true;
                    BattleRoyaleMod.LOGGER.warn("[BR-TDM-AMMO] 未找到兼容的 TACZ 弹药钩子，保留原版弹药规则");
                }
                ResourceLocation dimension = wanted && hookApplied ? player.level().dimension().location() : null;
                var previous = dimension != null ? ACTIVE.put(player.getUUID(), dimension) : ACTIVE.remove(player.getUUID());
                if (!Objects.equals(dimension, previous)) {
                    var buf = PacketByteBufs.create();
                    buf.writeBoolean(dimension != null);
                    if (dimension != null) buf.writeResourceLocation(dimension);
                    ServerPlayNetworking.send(player, CHANNEL, buf);
                }
            }
        });
    }
}
