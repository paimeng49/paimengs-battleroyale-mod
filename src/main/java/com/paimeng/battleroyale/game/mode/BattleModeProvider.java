package com.paimeng.battleroyale.game.mode;

/** Fabric 扩展入口 battleroyale:mode_provider；实现应返回可跨房间共享的无状态处理器。 */
public interface BattleModeProvider {
    GameModeHandler handler();
}
