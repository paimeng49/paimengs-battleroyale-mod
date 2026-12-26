package com.paimeng.battleroyale.game;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.item.MedicationManager;
import com.paimeng.battleroyale.item.ModItems;
import com.paimeng.battleroyale.network.MedicationSync;
import com.paimeng.battleroyale.team.MatchTeamManager;
import com.paimeng.battleroyale.util.BrText;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * [REVIVE-R246] 倒地救援状态机：<b>服务端独立 Tick 计时</b>，完整复用 r242 战术打药
 * 框架（{@code med_state} 同步通道 + 客户端中央进度条），废弃旧的
 * 「原版长按 {@code isUsingItem} + 每 tick 扫描蹲伏」两套判定。
 *
 * <p>两类会话：
 * <ol>
 *   <li><b>自救器读条</b>（{@link #beginSelfRevive}）：倒地玩家<b>右键点一下</b>
 *       {@link com.paimeng.battleroyale.item.SelfReviverItem} 即起条，200 tick（10 秒）。
 *       未倒地右键 → actionbar 提示「只有在倒地时才能使用自救器」，不起条。
 *       打断规则与打药一致：受击不打断、跳跃打断、切物品打断、
 *       <b>退出倒地状态打断</b>（被队友先救起 / 被淘汰等）。
 *       走满：消耗 1 个自救器（创造不扣）→ {@code DownedManager} 起身（10 点血）→
 *       清倒地减速 / 虚弱；打断：不消耗、不生效。</li>
 *   <li><b>队友 Shift 救援</b>（每 tick 扫描）：存活玩家按住潜行键
 *       （{@code isShiftKeyDown}，1.18.2 服务端从移动包标志位拿得到，无需 C2S 包）
 *       且 3 格内有同队倒地玩家 → 起 200 tick 救援条，
 *       <b>救援者与被救者双方</b>都收到进度条同步（文本不同、模式不同）。
 *       每 tick 严格校验：松开 Shift / 距离超 3 格 / 救援者被打倒或淘汰 /
 *       被救者不再处于倒地（被自救、被别的队友救走、被淘汰）/ 救援者切物品——
 *       任一命中立刻取消，双方收条。受击但没死<b>不打断</b>。
 *       走满：被救者起身（10 点血、清倒地减速），双方播放经验球拾取音效。
 *       被救者正在自救时允许救援照常开始，两边计时并行，
 *       谁先走完谁生效，另一条因「不再倒地」自动打断。</li>
 * </ol>
 *
 * <p>与打药的互斥（需求模块五）：正在救援时点医疗品 → 拒绝；
 * 正在打药时按 Shift 靠向队友 → 不起救援条。
 *
 * <p>线程约定：全部入口在服务端主线程（use 包 / END_SERVER_TICK / 断开事件），
 * 内部容器不加锁。客户端打断包（跳跃 / 切物品）由 {@code MedicationManager}
 * 的 med_abort 接收器在「该玩家名下没有打药读条」时转发到
 * {@link #handleClientAbort}。
 */
public final class ReviveManager {

    public static ReviveManager current() { return RoomManager.service(ReviveManager.class, ReviveManager::new); }

    /** 自救 / 队友救援统一时长：10 秒。 */
    public static final int REVIVE_TICKS = 10 * 20;
    /** 起条去重窗口（tick）：同一次右键被重发两包时只起一条。 */
    private static final int REBEGIN_COOLDOWN_TICKS = 2;
    /** 救援判定半径：3 格（平方）。 */
    private static final double RESCUE_RANGE_SQUARED = 3.0 * 3.0;
    /** 自救循环音效间隔（tick）。 */
    private static final int LOOP_SOUND_TICKS = 10;
    /** 救起 / 自救完成后的固定血量（与旧版口径一致，非满血）。 */
    private static final float REVIVED_HEALTH = 10.0F;

    /** 倒地玩家名下正在进行的自救器读条。 */
    private static final class SelfSession {
        final ServerPlayer player;
        final InteractionHand hand;
        final int startSlot;
        final ResourceKey<Level> startDimension;
        int elapsedTicks;
        int lastLoopSoundTick;

        SelfSession(ServerPlayer player, InteractionHand hand, int startSlot,
                    ResourceKey<Level> startDimension) {
            this.player = player;
            this.hand = hand;
            this.startSlot = startSlot;
            this.startDimension = startDimension;
        }
    }

    /** 一条进行中的队友救援（按被救者 UUID 索引）。 */
    private static final class RescueSession {
        final ServerPlayer rescuer;
        final ServerPlayer victim;
        final int rescuerStartSlot;
        final ResourceKey<Level> dimension;
        int elapsedTicks;

        RescueSession(ServerPlayer rescuer, ServerPlayer victim, int rescuerStartSlot,
                      ResourceKey<Level> dimension) {
            this.rescuer = rescuer;
            this.victim = victim;
            this.rescuerStartSlot = rescuerStartSlot;
            this.dimension = dimension;
        }
    }

    private final Map<UUID, SelfSession> selfRevives = new HashMap<>();
    /** 被救者 UUID → 救援会话。 */
    private final Map<UUID, RescueSession> rescues = new HashMap<>();
    /** 救援者 UUID → 被救者 UUID：一名救援者同时只能救一个人。 */
    private final Map<UUID, UUID> rescuerIndex = new HashMap<>();
    private final Map<UUID, Integer> lastBeginAtTick = new HashMap<>();

    private ReviveManager() {
    }

    // ------------------------------------------------------------------
    // 接线
    // ------------------------------------------------------------------

    /** 服务端入口注册（{@code BattleRoyaleMod.onInitialize} 调一次）。 */
    public void registerServer() {
        // 任一方下线：清掉涉及该玩家的所有会话，另一方的进度条当场收掉。
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                RoomManager.run(handler.player, () -> current().abortAllFor(handler.player.getUUID())));
    }

    /** 每 tick 推进（挂 END_SERVER_TICK）。 */
    public void tick(MinecraftServer server) {
        tickSelfRevives(server);
        tickRescues(server);
        scanRescueStarts(server);
    }

    // ------------------------------------------------------------------
    // 自救器（需求模块一 / 二 / 三）
    // ------------------------------------------------------------------

    /**
     * 右键触发入口（{@code SelfReviverItem#use} 服务端分支调用）。
     * 闸门顺序：未倒地 → 提示；已在自救 → 提示；重发包去重；全部通过才起条。
     */
    public InteractionResultHolder<ItemStack> beginSelfRevive(
            ServerPlayer player, InteractionHand hand, ItemStack stack) {
        UUID id = player.getUUID();
        int nowTick = player.level().getServer().getTickCount();

        if (!DownedManager.current().isDowned(id)) {
            // 需求模块一第 3 条：未倒地右键只提示，不触发读条。
            player.displayClientMessage(BrText.of("只有在倒地时才能使用自救器"), true);
            return InteractionResultHolder.fail(stack);
        }
        if (selfRevives.containsKey(id)) {
            player.displayClientMessage(BrText.of("正在自救中…"), true);
            return InteractionResultHolder.fail(stack);
        }
        Integer last = lastBeginAtTick.get(id);
        if (last != null && nowTick - last < REBEGIN_COOLDOWN_TICKS) {
            return InteractionResultHolder.fail(stack); // 同 tick 重复包的纯去重，静默吞掉
        }
        lastBeginAtTick.put(id, nowTick);

        int startSlot = hand == InteractionHand.MAIN_HAND ? player.getInventory().selected : -1;
        SelfSession s = new SelfSession(player, hand, startSlot, player.level().dimension());
        s.lastLoopSoundTick = nowTick;
        selfRevives.put(id, s);

        MedicationSync.sendStart(player, REVIVE_TICKS, stack.getDisplayName(),
                MedicationSync.MODE_SELF_REVIVE);
        playAt(player, SoundEvents.GENERIC_DRINK); // 起条先响一口，之后按间隔循环
        return InteractionResultHolder.consume(stack);
    }

    private void tickSelfRevives(MinecraftServer server) {
        if (selfRevives.isEmpty()) {
            return;
        }
        int nowTick = server.getTickCount();
        Iterator<Map.Entry<UUID, SelfSession>> it = selfRevives.entrySet().iterator();
        while (it.hasNext()) {
            SelfSession s = it.next().getValue();
            s.elapsedTicks++;
            if (!selfStillValid(s)) {
                it.remove();
                MedicationSync.sendStop(s.player, MedicationSync.REASON_ABORT);
                continue;
            }
            if (s.elapsedTicks >= REVIVE_TICKS) {
                it.remove();
                completeSelfRevive(s);
                continue;
            }
            if (nowTick - s.lastLoopSoundTick >= LOOP_SOUND_TICKS) {
                s.lastLoopSoundTick = nowTick;
                playAt(s.player, SoundEvents.GENERIC_DRINK);
            }
        }
    }

    /** 自救读条每 tick 校验（需求模块二：与打药同规则 + 退出倒地立刻打断）。 */
    private boolean selfStillValid(SelfSession s) {
        ServerPlayer player = s.player;
        if (player.isRemoved() || !player.isAlive()) {
            return false; // 死亡 / 移除
        }
        if (DownedManager.current().isEliminated(player.getUUID())) {
            return false; // 被淘汰兜底（正常流程 clearPlayer 已清会话，双保险）
        }
        if (!DownedManager.current().isDowned(player.getUUID())) {
            return false; // 退出倒地状态：被队友先救起 / 被拉起指令救回
        }
        if (!player.level().dimension().equals(s.startDimension)) {
            return false; // 离开起条时的维度（淘汰传送 / 回大厅）
        }
        if (s.hand == InteractionHand.MAIN_HAND
                && player.getInventory().selected != s.startSlot) {
            return false; // 切物品打断
        }
        return player.getItemInHand(s.hand).is(ModItems.SELF_REVIVER); // 物品被换掉 / 丢弃
    }

    /** 自救完成（需求模块三）：消耗 1 个 → 起身 → 清倒地减速。 */
    private void completeSelfRevive(SelfSession s) {
        ServerPlayer player = s.player;
        MedicationSync.sendStop(player, MedicationSync.REASON_COMPLETE);
        consumeOneSelfReviver(player);
        DownedManager.current().revive(player, REVIVED_HEALTH);
        player.displayClientMessage(BrText.of("你使用自救器恢复了战斗能力。"), true);
        playAt(player, SoundEvents.EXPERIENCE_ORB_PICKUP);
    }

    private void consumeOneSelfReviver(ServerPlayer player) {
        if (player.isCreative()) {
            return; // 创造不消耗（与打药口径一致）
        }
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (stack.is(ModItems.SELF_REVIVER)) {
                stack.shrink(1);
                return;
            }
        }
    }

    // ------------------------------------------------------------------
    // 队友 Shift 救援（需求模块一 ~ 四）
    // ------------------------------------------------------------------

    private void tickRescues(MinecraftServer server) {
        if (rescues.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<UUID, RescueSession>> it = rescues.entrySet().iterator();
        while (it.hasNext()) {
            RescueSession r = it.next().getValue();
            r.elapsedTicks++;
            if (!rescueStillValid(server, r)) {
                it.remove();
                rescuerIndex.remove(r.rescuer.getUUID());
                sendBothStops(r, MedicationSync.REASON_ABORT);
                continue;
            }
            if (r.elapsedTicks >= REVIVE_TICKS) {
                it.remove();
                rescuerIndex.remove(r.rescuer.getUUID());
                completeRescue(server, r);
            }
        }
    }

    /** 救援每 tick 严格校验（需求模块三）。 */
    private boolean rescueStillValid(MinecraftServer server, RescueSession r) {
        ServerPlayer rescuer = r.rescuer;
        if (rescuer.isRemoved() || !rescuer.isAlive()) {
            return false; // 救援者死亡 / 移除（受击但没死不打断——这里没查伤害）
        }
        if (DownedManager.current().isDowned(rescuer.getUUID())
                || DownedManager.current().isEliminated(rescuer.getUUID())) {
            return false; // 救援者自己被打倒 / 淘汰
        }
        if (!rescuer.isShiftKeyDown()) {
            return false; // 松开 Shift
        }
        if (rescuer.getInventory().selected != r.rescuerStartSlot) {
            return false; // 救援者切物品
        }
        if (!r.rescuer.level().dimension().equals(r.dimension)) {
            return false;
        }
        // 被救者按 UUID 现查（断线重连后引用会过期）。
        ServerPlayer victim = RoomManager.player(server, r.victim.getUUID());
        if (victim == null || victim.isRemoved() || !victim.isAlive()) {
            return false;
        }
        if (!DownedManager.current().isDowned(victim.getUUID())) {
            return false; // 已被自救拉起 / 被淘汰（clearPlayer 也会兜底清会话）
        }
        return rescuer.distanceToSqr(victim) <= RESCUE_RANGE_SQUARED; // 距离超 3 格打断
    }

    /** 扫描新的 Shift 救援起条机会（需求模块一：靠近倒地队友长按潜行）。 */
    private void scanRescueStarts(MinecraftServer server) {
        for (UUID victimId : DownedManager.current().downedPlayerIds()) {
            if (rescues.containsKey(victimId)) {
                continue; // 这名倒地者已有队友在救
            }
            ServerPlayer victim = RoomManager.player(server, victimId);
            if (victim == null || victim.isRemoved() || !victim.isAlive()) {
                continue;
            }
            for (ServerPlayer candidate : RoomManager.players(server)) {
                if (candidate.getUUID().equals(victimId)) {
                    continue;
                }
                if (candidate.isRemoved() || !candidate.isAlive()) {
                    continue;
                }
                if (DownedManager.current().isDowned(candidate.getUUID())
                        || DownedManager.current().isEliminated(candidate.getUUID())) {
                    continue;
                }
                if (!candidate.isShiftKeyDown()) {
                    continue; // 未按住潜行——照常下蹲，不做任何拦截
                }
                if (!MatchTeamManager.current().isTeammate(candidate.getUUID(), victimId)) {
                    continue; // 非同队
                }
                if (rescuerIndex.containsKey(candidate.getUUID())) {
                    continue; // 已在救别人
                }
                if (MedicationManager.INSTANCE.isMedicating(candidate.getUUID())) {
                    continue; // 打药与救援互斥（需求模块五）
                }
                if (!candidate.level().dimension().equals(victim.level().dimension())) {
                    continue;
                }
                if (candidate.distanceToSqr(victim) > RESCUE_RANGE_SQUARED) {
                    continue; // 3 格以外
                }
                startRescue(candidate, victim);
                break; // 一名倒地者同一 tick 只选一名救援者（第一个满足条件的）
            }
        }
    }

    private void startRescue(ServerPlayer rescuer, ServerPlayer victim) {
        RescueSession r = new RescueSession(rescuer, victim,
                rescuer.getInventory().selected, rescuer.level().dimension());
        rescues.put(victim.getUUID(), r);
        rescuerIndex.put(rescuer.getUUID(), victim.getUUID());
        // 需求模块二：进度同时发给救援者与被救者，文本不同、拦截模式不同。
        MedicationSync.sendStart(rescuer, REVIVE_TICKS, BrText.of("正在救援队友..."),
                MedicationSync.MODE_RESCUE_RESCUER);
        MedicationSync.sendStart(victim, REVIVE_TICKS, BrText.of("队友正在救援你..."),
                MedicationSync.MODE_RESCUE_VICTIM);
    }

    /** 救援完成（需求模块四）：被救者起身（10 点血、清倒地减速），双方收条 + 音效。 */
    private void completeRescue(MinecraftServer server, RescueSession r) {
        ServerPlayer rescuer = r.rescuer;
        ServerPlayer victim = RoomManager.player(server, r.victim.getUUID());
        MedicationSync.sendStop(rescuer, MedicationSync.REASON_COMPLETE);
        if (victim == null || victim.isRemoved()
                || !DownedManager.current().isDowned(victim.getUUID())) {
            return; // 极端竞态：上一 tick 校验后已被自救拉起 / 淘汰
        }
        MedicationSync.sendStop(victim, MedicationSync.REASON_COMPLETE);
        DownedManager.current().revive(victim, REVIVED_HEALTH);
        rescuer.displayClientMessage(BrText.of("救援成功。"), true);
        victim.displayClientMessage(BrText.of("你已被队友救起。"), true);
        // 需求模块四第 3 条：双方播放原版经验球拾取音效。
        playAt(rescuer, SoundEvents.EXPERIENCE_ORB_PICKUP);
        playAt(victim, SoundEvents.EXPERIENCE_ORB_PICKUP);
    }

    // ------------------------------------------------------------------
    // 客户端打断包路由（med_abort：打药状态机查无此人时转发过来）
    // ------------------------------------------------------------------

    /**
     * 处理客户端上报的跳跃 / 切物品打断。
     * 归属判定：优先自救会话（本人）；其次「以该玩家为救援者」的救援会话。
     * 被救者视角的条是被动条，客户端不会发打断包，这里防御性忽略。
     */
    public void handleClientAbort(ServerPlayer player, int reason) {
        UUID id = player.getUUID();
        if (selfRevives.containsKey(id)) {
            if (reason == MedicationSync.ABORT_JUMP || reason == MedicationSync.ABORT_SWITCH) {
                abortSelfRevive(id);
            }
            return;
        }
        UUID victimId = rescuerIndex.get(id);
        if (victimId != null) {
            RescueSession r = rescues.get(victimId);
            // 救援视角只认「切物品」；跳跃在按住 Shift 时本就不可能成立。
            if (r != null && r.rescuer.getUUID().equals(id)
                    && reason == MedicationSync.ABORT_SWITCH) {
                rescues.remove(victimId);
                rescuerIndex.remove(id);
                sendBothStops(r, MedicationSync.REASON_ABORT);
            }
        }
    }

    // ------------------------------------------------------------------
    // 对外查询 / 清理（DownedManager 与各入口用）
    // ------------------------------------------------------------------

    /** 该玩家是否正在自救（打药互斥用）。 */
    public boolean isSelfReviving(UUID playerId) {
        return selfRevives.containsKey(playerId);
    }

    /** 该玩家是否正在当救援者（打药互斥、重复起条判定用）。 */
    public boolean isRescuingAsRescuer(UUID playerId) {
        return rescuerIndex.containsKey(playerId);
    }

    /** 救援者 UUID（供 {@code DownedManager.sync} 的 DownedSyncPayload 显示）；无救援返回 null。 */
    public UUID rescuerOf(UUID victimId) {
        RescueSession r = rescues.get(victimId);
        return r == null ? null : r.rescuer.getUUID();
    }

    /** 救援已进行的 tick 数；无救援返回 0。 */
    public int rescueProgressOf(UUID victimId) {
        RescueSession r = rescues.get(victimId);
        return r == null ? 0 : r.elapsedTicks;
    }

    /** 清掉涉及该玩家的一切会话（自救 / 作为救援者 / 作为被救者），并给活人收条。 */
    public void abortAllFor(UUID playerId) {
        abortSelfRevive(playerId);
        abortRescueAsVictim(playerId);
        abortRescueAsRescuer(playerId);
    }

    /** 打断某人的自救读条（不发聊天、只收条）。 */
    public void abortSelfRevive(UUID playerId) {
        SelfSession s = selfRevives.remove(playerId);
        if (s != null && !s.player.isRemoved()) {
            MedicationSync.sendStop(s.player, MedicationSync.REASON_ABORT);
        }
    }

    private void abortRescueAsVictim(UUID victimId) {
        RescueSession r = rescues.remove(victimId);
        if (r == null) {
            return;
        }
        rescuerIndex.remove(r.rescuer.getUUID());
        sendBothStops(r, MedicationSync.REASON_ABORT);
    }

    private void abortRescueAsRescuer(UUID rescuerId) {
        UUID victimId = rescuerIndex.remove(rescuerId);
        if (victimId == null) {
            return;
        }
        RescueSession r = rescues.remove(victimId);
        if (r != null) {
            sendBothStops(r, MedicationSync.REASON_ABORT);
        }
    }

    /** 给救援双方发收条包（离线 / 已移除的发送端由 canSend 天然吞掉）。 */
    private void sendBothStops(RescueSession r, int reason) {
        if (!r.rescuer.isRemoved()) {
            MedicationSync.sendStop(r.rescuer, reason);
        }
        if (!r.victim.isRemoved()) {
            MedicationSync.sendStop(r.victim, reason);
        }
    }

    /** 对局重置：清空全部会话（先给在场双方发收条包，别让大厅挂残影进度条）。 */
    public void resetAll() {
        for (SelfSession s : selfRevives.values()) {
            if (!s.player.isRemoved()) {
                MedicationSync.sendStop(s.player, MedicationSync.REASON_ABORT);
            }
        }
        selfRevives.clear();
        for (RescueSession r : rescues.values()) {
            sendBothStops(r, MedicationSync.REASON_ABORT);
        }
        rescues.clear();
        rescuerIndex.clear();
        lastBeginAtTick.clear();
    }

    private static void playAt(ServerPlayer player, SoundEvent event) {
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                event, player.getSoundSource(), 0.9F, 1.0F);
    }
}
