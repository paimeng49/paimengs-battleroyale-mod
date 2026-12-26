package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.match.RoomManager;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;

public final class AssaultEliminationSound {
    public static final ResourceLocation ID = new ResourceLocation("battleroyale", "elimination_death");
    public static final ResourceLocation FILE = new ResourceLocation("battleroyale", "sounds/elimination_death.ogg");
    private static final SoundEvent SOUND = SoundEvent.createFixedRangeEvent(ID, 64);
    private static final String ASSET = "/assets/" + FILE.getNamespace() + "/" + FILE.getPath();
    private static boolean available;

    public static void register() {
        Registry.register(BuiltInRegistries.SOUND_EVENT, ID, SOUND);
        available = AssaultEliminationSound.class.getResource(ASSET) != null;
        if (!available) BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 缺少 {}；攻防淘汰音效将静默。", FILE);
    }

    static void play(LivingEntity victim) {
        var room = RoomManager.current();
        if (!available || !(victim.level() instanceof ServerLevel level) || level.dimension() != room.dimension) return;
        level.playSound(null, victim.getX(), victim.getY(), victim.getZ(), SOUND, SoundSource.PLAYERS, 1.0F, 1.0F);
    }

    private AssaultEliminationSound() {}
}
