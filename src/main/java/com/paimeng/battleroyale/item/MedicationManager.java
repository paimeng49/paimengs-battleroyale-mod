package com.paimeng.battleroyale.item;
import com.paimeng.battleroyale.match.RoomManager;

import com.paimeng.battleroyale.game.DownedManager;
import com.paimeng.battleroyale.network.MedicationSync;
import com.paimeng.battleroyale.util.BrText;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * [MED-R242] 打药状态机：<b>服务端独立 Tick 计时器</b>，与原版 {@code usingItem}
 * 长按体系完全脱钩（r241 的长按残留判定 / 「必须在比赛维度」判定全部废弃）。
 *
 * <p>流程（对应需求模块一）：
 * <ol>
 *   <li>玩家右键点一下医疗物品 → {@code Item#use} 的服务端分支（等价于
 *       「立刻向服务端发开始打药包」，走的是原版 use 包但<b>不进入</b>原版使用状态）；</li>
 *   <li>{@link #begin} 起一条读条放进本状态机的 {@link #active} 表——
 *       计时完全由 {@link #tick}（挂 END_SERVER_TICK）按 tick 推进，
 *       松开右键 / 原版收条 / {@code UseAnim} 都碰不到它；</li>
 *   <li>{@code UseAnim} 在 {@link MedicalItem} 里固定 {@code NONE}，
 *       原版不会接管动画，也不会把玩家置入 {@code isUsingItem} 状态。</li>
 * </ol>
 *
 * <p>每 tick 的打断判定（对应需求模块二，全部在服务端权威执行）：
 * <ul>
 *   <li><b>跳跃：打断</b>——1.20.1 的 {@code player.jumping} 字段只在客户端存在
 *       （移动包不带输入状态，服务端该字段恒为 false），所以跳跃由客户端
 *       {@code ClientMedicationState} 每 tick 读 {@code jumping} + 预测起跳，
 *       当场发 {@code med_abort}「跳跃事件」包，服务端验证后取消；</li>
 *   <li><b>切物品：打断</b>——起条时记录 {@code getInventory().selected}，
 *       服务端每 tick 比对，槽位一变立刻取消（客户端也同步比对、零延迟收条）；</li>
 *   <li><b>受击：不打断</b>——本类没有任何伤害监听，伤害 / 击退 / 爆炸都
 *       不会碰到这条读条；</li>
 *   <li><b>移动：不打断</b>——不锁位移，只挂 -30% 移速修饰符；</li>
 *   <li>其余兜底：死亡、被击倒、离开起条时的维度（淘汰传送 / 回大厅 / 结算）、
 *       手里物品被换掉或丢弃。</li>
 * </ul>
 *
 * <p>需求模块三（减速）：起条挂 transient 的 {@code MOVEMENT_SPEED} -30%
 * AttributeModifier（MULTIPLY_TOTAL 按百分比乘；绝不能用 ADDITION——
 * 玩家基础移速才 0.1，直接加 -0.3 会把速度打负、人完全动不了）；<b>完成与打断两条路径都会立刻摘除</b>（{@link #battleroyale$finish}
 * 第一行就是摘修饰符），transient 不落盘，登出 / 崩服也不会把减速带进存档。
 *
 * <p>需求模块四（进度与结算）：服务端 {@code med_state} 包通知客户端起 / 收条，
 * 客户端按 tick 自走进度条；倒计时走满才消耗 1 个物品（创造不消耗）、
 * 回血 / 上 Buff、摘减速。同一玩家同时只允许一条读条，
 * 打药期间再点右键会在 actionbar 提示「正在打药中」。
 *
 * <p>线程约定：全部入口都在服务端主线程（use 包 / tick / 断开事件），
 * 内部容器不加锁。
 */
public final class MedicationManager {

    public static final MedicationManager INSTANCE = new MedicationManager();

    /** 打药减速修饰符（固定 UUID；transient，不落盘）。 */
    private static final UUID SLOWDOWN_ID =
            UUID.fromString("3b7e51c4-9d02-4a8f-b6e1-0c47a9d52e18");
    private static final String SLOWDOWN_NAME = "battleroyale.medication_slow";
    /** -30% 移速（MULTIPLY_TOTAL：在总移速上乘 (1 − 0.30)）。 */
    private static final double SLOW_AMOUNT = -0.30;

    /**
     * 同一玩家两次「起条」的最小间隔（tick）：纯粹给「一次点击被重发两次包」
     * 去重用。原版不再有任何长按重发问题——读条不依赖使用状态，
     * 按住右键期间重复起条请求会先被「已在打药」分支拦下。
     */
    private static final int REBEGIN_COOLDOWN_TICKS = 2;
    /** 打药期间循环音效间隔（tick）。 */
    private static final int LOOP_SOUND_TICKS = 10;

    /** 一名玩家当前正在进行的打药。 */
    private static final class Active {
        final ServerPlayer player;
        final InteractionHand hand;
        final MedicalItem item;
        final int totalTicks;
        /** 起条时的快捷栏选中槽（副手为 -1 不查）——「切物品打断」的基准。 */
        final int startSlot;
        /** 起条时所在维度——离开该维度（淘汰传送 / 回大厅 / 结算）才打断。 */
        final ResourceKey<Level> startDimension;
        int elapsedTicks;
        int lastLoopSoundTick;

        Active(ServerPlayer player, InteractionHand hand, MedicalItem item, int totalTicks,
               int startSlot, ResourceKey<Level> startDimension) {
            this.player = player;
            this.hand = hand;
            this.item = item;
            this.totalTicks = totalTicks;
            this.startSlot = startSlot;
            this.startDimension = startDimension;
        }
    }

    private final Map<UUID, Active> active = new HashMap<>();
    private final Map<UUID, Integer> lastBeginAtTick = new HashMap<>();

    private MedicationManager() {
    }

    // ------------------------------------------------------------------
    // 接线
    // ------------------------------------------------------------------

    /** 服务端入口注册（{@code BattleRoyaleMod.onInitialize} 调一次）。 */
    public void registerServer() {
        ServerPlayNetworking.registerGlobalReceiver(
                MedicationSync.ABORT_CHANNEL, (server, player, handler, buf, responseSender) -> {
                    int reason = MedicationSync.decodeAbortReason(buf);
                    if (reason < 0) {
                        return; // 脏包丢弃
                    }
                    // [REVIVE-R246] 同一条 med_abort 通道现在也承载自救 / 救援视角的打断：
                    // 该玩家名下没有打药读条时，转发给倒地救援状态机归属判定。
                    server.execute(() -> RoomManager.run(player, () -> {
                    if (!handleAbortRequest(player)) {
                        com.paimeng.battleroyale.game.ReviveManager.current()
                                .handleClientAbort(player, reason);
                    }
                    }));
                });
        // 打药中途下线：本地记录直接丢弃（transient 修饰符不随存档走，无需摘除）。
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                active.remove(handler.player.getUUID()));
    }

    /** 每 tick 推进所有打药（挂 END_SERVER_TICK）。 */
    public void tick(MinecraftServer server) {
        if (active.isEmpty()) {
            return;
        }
        int nowTick = server.getTickCount();
        Iterator<Map.Entry<UUID, Active>> it = active.entrySet().iterator();
        while (it.hasNext()) {
            Active a = it.next().getValue();
            a.elapsedTicks++;

            if (!battleroyale$stillValid(a)) {
                it.remove();
                battleroyale$finish(a, false);
                continue;
            }
            if (a.elapsedTicks >= a.totalTicks) {
                it.remove();
                battleroyale$finish(a, true);
                continue;
            }
            // 持续打药音效：每 LOOP_SOUND_TICKS 播一口（服务端广播，周围玩家同样能听到）。
            if (nowTick - a.lastLoopSoundTick >= LOOP_SOUND_TICKS) {
                a.lastLoopSoundTick = nowTick;
                battleroyale$loopSound(a);
            }
        }
    }

    /** 服务端主线程每 tick 校验：这条读条还允许继续吗？ */
    private boolean battleroyale$stillValid(Active a) {
        ServerPlayer player = a.player;
        if (player.isRemoved() || !player.isAlive()) {
            return false; // 死亡 / 移除
        }
        if (RoomManager.call(player, () -> DownedManager.current().isDowned(player.getUUID()))) {
            return false; // 被击倒当场打断（击倒后原版本身也用不了物品）
        }
        // 离开起条时的维度才打断（淘汰传送 / br leave 回大厅 / 结算弹回主世界）；
        // 不再要求「必须在比赛维度」——大厅 / 主城 / 测试世界都能正常打药。
        if (!player.level().dimension().equals(a.startDimension)) {
            return false;
        }
        // 切物品打断（需求模块二第 2 条）：主手起条时记的快捷栏槽位一变，立刻取消。
        if (a.hand == InteractionHand.MAIN_HAND
                && player.getInventory().selected != a.startSlot) {
            return false;
        }
        // 物品被丢弃 / 消耗 / 换成别的：手里（该手）已不是开始打药时的那种医疗物品。
        ItemStack held = player.getItemInHand(a.hand);
        return held.getItem() == a.item && (a.item.getStrategy() != MedicalItem.Strategy.WARM_PAD
                || com.paimeng.battleroyale.game.FrozenMode.tracksTemperature(player));
    }

    // ------------------------------------------------------------------
    // 对外入口
    // ------------------------------------------------------------------

    /** 是否正在打药（同一玩家同时只允许一条读条）。 */
    public boolean isMedicating(UUID playerId) {
        return active.containsKey(playerId);
    }

    /**
     * 右键触发入口（{@link MedicalItem#use} 服务端分支调用）。
     *
     * <p>闸门顺序（需求模块四第 3 条）：已在打药 → actionbar 提示不吃第二口 →
     * 重发包去重 → 血量条件 → 全部通过才起条并通知客户端。
     */
    public InteractionResultHolder<ItemStack> begin(ServerPlayer player, InteractionHand hand, ItemStack stack) {
        UUID id = player.getUUID();
        int nowTick = player.level().getServer().getTickCount();

        if (active.containsKey(id)) {
            // 打药期间再点右键：提示「正在打药中」，不重起、不叠加。
            player.displayClientMessage(BrText.of("正在打药中…"), true);
            return InteractionResultHolder.fail(stack);
        }

        // [REVIVE-R246 模块五] 与倒地救援体系互斥：
        // 倒地只能用自救器；正在当救援者时也不允许分心打药（救援条优先）。
        if (RoomManager.call(player, () -> DownedManager.current().isDowned(id))) {
            player.displayClientMessage(BrText.of("倒地时无法使用医疗物品，请右键使用自救器"), true);
            return InteractionResultHolder.fail(stack);
        }
        if (RoomManager.call(player, () -> com.paimeng.battleroyale.game.ReviveManager.current().isRescuingAsRescuer(id))) {
            player.displayClientMessage(BrText.of("正在救援队友，无法打药"), true);
            return InteractionResultHolder.fail(stack);
        }

        Integer last = lastBeginAtTick.get(id);
        if (last != null && nowTick - last < REBEGIN_COOLDOWN_TICKS) {
            return InteractionResultHolder.fail(stack); // 同 tick 重复包的纯去重，静默吞掉
        }
        lastBeginAtTick.put(id, nowTick);

        MedicalItem item = (MedicalItem) stack.getItem();
        String reject = item.rejectReason(player);
        if (reject != null) {
            player.displayClientMessage(BrText.of(reject), true);
            return InteractionResultHolder.fail(stack);
        }

        int startSlot = hand == InteractionHand.MAIN_HAND ? player.getInventory().selected : -1;
        Active a = new Active(player, hand, item, item.getUseTicks(),
                startSlot, player.level().dimension());
        a.lastLoopSoundTick = nowTick;
        active.put(id, a);
        battleroyale$applySlowdown(player, true); // 需求模块三：起条挂 -30% 移速

        MedicationSync.sendStart(player, a.totalTicks, stack.getDisplayName(),
                MedicationSync.MODE_MED);
        battleroyale$loopSound(a); // 起条先响一口，之后按间隔循环
        return InteractionResultHolder.consume(stack);
    }

    /**
     * 客户端上报打断（跳跃 / 切物品）：服务端验证「确实在打」后结算为打断。
     * [REVIVE-R246] 返回是否命中打药读条——没命中时接收器把包转交倒地救援状态机。
     */
    private boolean handleAbortRequest(ServerPlayer player) {
        Active a = active.remove(player.getUUID());
        if (a == null) {
            return false; // 没有在打药：交给上层路由（自救 / 救援会话）
        }
        battleroyale$finish(a, false);
        return true;
    }

    /** 对局强制收尾（玩家退出比赛维度 / 被移除时的兜底，主线程）。 */
    public void abortAllOf(UUID playerId) {
        Active a = active.remove(playerId);
        if (a != null) {
            battleroyale$finish(a, false);
        }
    }

    // ------------------------------------------------------------------
    // 结算
    // ------------------------------------------------------------------

    /**
     * 结束一条读条。
     *
     * @param completed true = 进度走满（结算 + 消耗），false = 打断（什么都不给）
     */
    private void battleroyale$finish(Active a, boolean completed) {
        ServerPlayer player = a.player;
        // 需求模块三：无论完成还是打断，第一件事就是摘掉移速惩罚，防止永久变慢。
        battleroyale$applySlowdown(player, false);
        if (!player.isRemoved()) {
            MedicationSync.sendStop(player,
                    completed ? MedicationSync.REASON_COMPLETE : MedicationSync.REASON_ABORT);
        }
        if (!completed) {
            return; // 打断：不消耗药品、不回血、不加 Buff，只摘减速（上面已摘）
        }

        ItemStack stack = player.getItemInHand(a.hand);
        if (stack.getItem() != a.item) {
            return; // 理论上到不了这里（stillValid 刚查过），双保险
        }
        a.item.applyEffects(player); // 需求模块四第 2 条：回血 / Buff

        if (a.item.getStrategy() == MedicalItem.Strategy.WARM_PAD) {
            player.level().playSound(null, player.blockPosition(), SoundEvents.WOOL_PLACE, player.getSoundSource(), 1, 1);
            if (!player.getAbilities().instabuild) stack.shrink(1);
            return;
        }
        // 完成音效：generic.drink + 爱心粒子（服务端广播重载，勿传 null 玩家——r153 崩溃教训）。
        RandomSource random = player.level().getRandom();
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.GENERIC_DRINK, player.getSoundSource(), 1.0F,
                0.8F + random.nextFloat() * 0.4F);
        if (player.level() instanceof ServerLevel serverLevel) {
            serverLevel.sendParticles(ParticleTypes.HEART,
                    player.getRandomX(0.6), player.getY() + player.getBbHeight() * 0.8,
                    player.getRandomZ(0.6), 4, 0.25, 0.15, 0.25, 0.01);
        }

        if (!player.getAbilities().instabuild) {
            stack.shrink(1); // 需求模块四第 2 条：完成才扣 1 个
        }
    }

    /** 挂 / 摘 30% 移速惩罚（MULTIPLY_TOTAL）。transient：不持久化，登出 / 崩服都不会把减速带进存档。 */
    private void battleroyale$applySlowdown(ServerPlayer player, boolean on) {
        AttributeInstance speed = player.getAttribute(Attributes.MOVEMENT_SPEED);
        if (speed == null) {
            return;
        }
        if (on) {
            speed.removeModifier(SLOWDOWN_ID); // 幂等：先摘旧的再挂新的
            speed.addTransientModifier(new AttributeModifier(
                    SLOWDOWN_ID, SLOWDOWN_NAME, SLOW_AMOUNT, AttributeModifier.Operation.MULTIPLY_TOTAL));
        } else {
            speed.removeModifier(SLOWDOWN_ID);
        }
    }

    /** 打药进行中的循环音效：治疗类播咀嚼，饮料 / 止痛药播喝水。 */
    private void battleroyale$loopSound(Active a) {
        ServerPlayer player = a.player;
        RandomSource random = player.level().getRandom();
        boolean drink = a.item.getStrategy() == MedicalItem.Strategy.BUFF_ONLY;
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                a.item.getStrategy() == MedicalItem.Strategy.WARM_PAD ? SoundEvents.WOOL_HIT :
                        drink ? SoundEvents.GENERIC_DRINK : SoundEvents.GENERIC_EAT,
                player.getSoundSource(), 0.9F,
                0.85F + random.nextFloat() * 0.3F);
    }
}
