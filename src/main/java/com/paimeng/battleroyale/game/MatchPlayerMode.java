package com.paimeng.battleroyale.game;

import net.minecraft.world.level.GameType;

/** 进房前的游戏模式，随玩家存档与重生保留。 */
public interface MatchPlayerMode {
    GameType battleroyale$getOriginalMode();
    void battleroyale$setOriginalMode(GameType mode);
}
