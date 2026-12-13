package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.mixin.LivingEntityJumpingAccessor;
import com.paimeng.battleroyale.network.MedicationSync;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;

/**
 * [MED-R241 模块二] 客户端打药状态副本 + 打断拦截。
 *
 * <p>状态来源：服务端 {@code med_state} 包（op=1 起条 / op=2 收条）。
 * 进度走时：客户端自己在 {@link #onTickStart} 里按 tick 累加（服务端不逐 tick 发包），
 * 因此本端可以<b>零延迟</b>地做两件需求指定的拦截：
 * <ul>
 *   <li><b>跳跃</b>：每 tick 读 {@code player.jumping}（原版输入写入的跳跃标志，
 *       服务端拿不到），外加「空格按住 且 脚踩地面」的本 tick 起跳预测——
 *       命中任一即收条（本地先清，进度条当帧消失）并向服务端发 abort 请求；</li>
 *   <li><b>切换物品</b>：比对快捷栏选中槽（1-9 按键与滚轮都只改这个值），
 *       变化即打断。</li>
 * </ul>
 * 服务端收到请求后验证「确实在这名玩家名下有进行中的打药」才会真正取消并同步
 * （摘减速、发收条包）；即便请求包丢了，服务端的每 tick 手持物品校验也会兜底。
 *
 * <p>受伤<b>不打断</b>：这里没有任何伤害监听——状态机与服务端原版 usingItem
 * 完全脱钩，伤害路径天然碰不到它。
 *
 * <p>线程约定：收包回调里先 {@code client.execute} 回主线程再写；
 * {@link #onTickStart} 在客户端 tick 主线程；渲染线程只读 volatile 字段。
 */
@Environment(EnvType.CLIENT)
public final class ClientMedicationState {

    private static volatile boolean active = false;
    private static volatile int totalTicks = 0;
    private static volatile int elapsedTicks = 0;
    private static volatile Component label = null;
    /** [REVIVE-R246] 当前这条读条的模式（{@link MedicationSync} MODE_* 常量）。 */
    private static volatile int mode = MedicationSync.MODE_MED;

    /** 上一 tick 的快捷栏选中槽（-1 = 尚未采样，避免进世界第一帧误报切物品）。 */
    private static int prevSelectedSlot = -1;

    private ClientMedicationState() {
    }

    /** 服务端通知开始打药（默认 MODE_MED，保持旧调用点兼容）。 */
    public static void start(int total, Component name) {
        start(total, name, MedicationSync.MODE_MED);
    }

    /**
     * [REVIVE-R246] 服务端通知开始一条读条（打药 / 自救 / 救援共用）。
     * mode 决定本端拦截规则：
     * MODE_MED / MODE_SELF_REVIVE 跳跃 + 切物品打断；
     * MODE_RESCUE_RESCUER 只有切物品打断（松 Shift 由服务端权威判）；
     * MODE_RESCUE_VICTIM 被动展示，不上报任何打断。
     */
    public static void start(int total, Component name, int mode) {
        active = true;
        totalTicks = Math.max(1, total);
        elapsedTicks = 0;
        label = name;
        ClientMedicationState.mode = mode;
    }

    /** 结束（完成或打断）：只收条，不再反向发包。 */
    public static void stop() {
        active = false;
        elapsedTicks = 0;
        label = null;
        mode = MedicationSync.MODE_MED;
    }

    public static boolean isActive() {
        return active;
    }

    /** 进度 [0,1]；tickDelta 是当前帧内插值，让进度条平滑。 */
    public static float progress(float tickDelta) {
        if (!active || totalTicks <= 0) {
            return 0.0F;
        }
        float shown = Math.min(elapsedTicks + tickDelta, totalTicks);
        return Math.min(1.0F, Math.max(0.0F, shown / totalTicks));
    }

    public static Component label() {
        return label;
    }

    /**
     * [START_CLIENT_TICK] 每 tick 入口：走进度 + 跳跃 / 切物品拦截。
     * 放在 tick <b>开始</b>做判定：这一帧玩家若真会起跳，此刻仍是
     * 「空格按住 且 onGround」，比 END 阶段（人已离地）可靠；
     * 连续跳（按住空格落地即弹）也能在触地帧被抓到。
     */
    public static void onTickStart(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) {
            stop();
            prevSelectedSlot = -1;
            return;
        }
        int slot = player.getInventory().selected;
        if (!active) {
            prevSelectedSlot = slot;
            return;
        }
        // 本地兜底：万一收条包丢失，本地多走 2 秒强制收条，不留永挂进度条。
        if (elapsedTicks > totalTicks + 40) {
            stop();
            prevSelectedSlot = slot;
            return;
        }

        // [MED-R242 模块二] 跳跃打断——需求原话的 player.jumping：
        // LocalPlayer.jumping 每 tick 由跳跃键输入写入（服务端该字段不同步、恒 false），
        // 所以在这里读它并作为「发生了跳跃事件」上报 med_abort 包。
        // 再叠加「空格按住且脚踩地面」的本 tick 预测，起跳当帧就能收条（零延迟）。
        // [REVIVE-R246] 按模式分支：
        //  - 被动条（被救者视角）：完全不拦截、不上报，只走进度；
        //  - 救援者视角：只盯「切物品」，按住 Shift 时跳跃本就不成立；
        //  - 打药 / 自救：跳跃 + 切物品都打断。
        if (mode == MedicationSync.MODE_RESCUE_VICTIM) {
            prevSelectedSlot = slot;
            elapsedTicks++;
            return;
        }
        boolean watchJump = mode == MedicationSync.MODE_MED || mode == MedicationSync.MODE_SELF_REVIVE;
        boolean jumped = watchJump
                && (((LivingEntityJumpingAccessor) player).battleroyale$isJumping()
                    || (client.options.keyJump.isDown() && player.onGround()));
        boolean switched = prevSelectedSlot >= 0 && slot != prevSelectedSlot;
        prevSelectedSlot = slot;
        if (jumped || switched) {
            // 先本地立刻收条（手感零延迟），再请服务端权威打断。
            int reason = jumped ? MedicationSync.ABORT_JUMP : MedicationSync.ABORT_SWITCH;
            stop();
            MedicationSync.sendAbortRequest(reason);
            return;
        }
        elapsedTicks++;
    }
}
