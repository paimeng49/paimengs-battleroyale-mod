package com.paimeng.battleroyale.game.mode;

import com.paimeng.battleroyale.match.MatchRoom;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;

/** 在服务端主线程回调。处理器在房间之间共享，可变的对局数据必须放在房间内。 */
public interface GameModeHandler {
    String modeId();
    String displayName();

    /** 尚未实现的模式可供编辑，但不可匹配或开局。 */
    default boolean playable() { return true; }

    default void onMatchStart(MatchRoom room) {}
    default void onServerTick(MatchRoom room) {}

    /** killer 可以为空；player 也可能是人机。 */
    default void onPlayerEliminated(MatchRoom room, LivingEntity player, LivingEntity killer) {}

    /** 玩家实体在真实死亡后重建；这不保证该玩家已重新参战。 */
    default void onPlayerRespawn(MatchRoom room, ServerPlayer player) {}

    /** 返回 true 时正常进入结算。无人参赛和对局超时仍由房间统一兜底。 */
    boolean checkVictory(MatchRoom room);
}
