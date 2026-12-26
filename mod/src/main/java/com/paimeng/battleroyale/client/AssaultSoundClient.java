package com.paimeng.battleroyale.client;

import com.mojang.blaze3d.audio.OggAudioStream;
import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.game.mode.AssaultEliminationSound;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.IOException;

final class AssaultSoundClient {
    static void register() {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(new SimpleSynchronousResourceReloadListener() {
            @Override public ResourceLocation getFabricId() { return AssaultEliminationSound.ID; }

            @Override public void onResourceManagerReload(ResourceManager manager) {
                try (var input = manager.open(AssaultEliminationSound.FILE);
                     var audio = new OggAudioStream(input)) {
                    audio.readAll();
                } catch (IOException | RuntimeException error) {
                    BattleRoyaleMod.LOGGER.warn("[BR-ASSAULT] 无法加载 {}；攻防淘汰音效可能静默。",
                            AssaultEliminationSound.FILE, error);
                }
            }
        });
    }

    private AssaultSoundClient() {}
}
