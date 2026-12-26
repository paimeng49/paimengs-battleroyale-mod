package com.paimeng.battleroyale.entity;

import com.paimeng.battleroyale.BattleRoyaleMod;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

public final class ModEntities {
    public static final EntityType<AirdropEntity> AIRDROP = Registry.register(
            net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "airdrop"),
            EntityType.Builder.<AirdropEntity>of(AirdropEntity::new, MobCategory.MISC)
                    .sized(2.0F, 2.5F)
                    .clientTrackingRange(256)
                    .updateInterval(1)
                    .build("airdrop"));

    /** [BR-REDZONE 模块四] 轰炸区炸弹：黑色卡通圆球，高空坠落落地爆炸。 */
    public static final EntityType<BombEntity> BOMB = Registry.register(
            net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "bomb"),
            EntityType.Builder.<BombEntity>of(BombEntity::new, MobCategory.MISC)
                    .sized(0.6F, 0.6F)
                    .clientTrackingRange(128)
                    .updateInterval(1)
                    .build("bomb"));

    public static final EntityType<BattleRoyaleBot> BATTLE_ROYALE_BOT = Registry.register(
            net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE,
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "battle_royale_bot"),
            EntityType.Builder.<BattleRoyaleBot>of(BattleRoyaleBot::new, MobCategory.MONSTER)
                    .sized(0.6F, 1.8F).clientTrackingRange(64).updateInterval(1).build("battle_royale_bot"));

    private ModEntities() {
    }

    public static void register() {
        BattleRoyaleMod.LOGGER.info("[BR-AIRDROP] 自定义空投实体已注册：{}", AIRDROP);
    }
}
