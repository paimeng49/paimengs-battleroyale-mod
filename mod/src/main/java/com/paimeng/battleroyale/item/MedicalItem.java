package com.paimeng.battleroyale.item;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.UseAnim;
import net.minecraft.world.level.Level;

/**
 * [MED-R241 模块二/三] 大逃杀医疗物品基类：<b>点击右键触发</b>的战术打药。
 *
 * <p>旧机制（r149）是原版长按 {@code UseAnim.EAT} 读条；现在改为：
 * <ul>
 *   <li>右键<b>点一下</b>（{@link #use}）即起条，不再要求按住；
 *       {@link #getUseAnimation(ItemStack)} 返回 {@link UseAnim#NONE}——
 *       不播原版进食动画，视觉反馈由 HUD 上的自定义进度条负责；</li>
 *   <li>读条计时、打断判定、结算与消耗全部在 {@link MedicationManager}
 *       （服务端权威），本类只负责：入口转交 + 条件校验 + 效果定义；</li>
 *   <li>打断规则：受伤不打断、跳跃打断、切物品打断、移动自由（30% 减速）；
 *       打断不消耗药品、不生效。</li>
 * </ul>
 *
 * <p>读条秒数（{@code useSeconds}，服务端 tick 计时）：
 * 绷带 2 / 急救包 6 / <b>医疗箱 8（r241 从 10 下调）</b> / 饮料 4 / 止痛药 6。
 *
 * <p>饱食度自然回血在大逃杀维度已被 {@code mixin.FoodDataMixin} 整体拦截，
 * 医疗物品是这个维度里唯一的「非 Buff」回血手段；生命恢复效果
 * （MobEffects.REGENERATION）与治疗药水走 LivingEntity 自己的通道，不受影响。
 */
public final class MedicalItem extends Item {

    /** 治疗策略（决定起条前校验与完成后的血量结算方式）。 */
    public enum Strategy {
        /** 绷带：瞬间 +5 血（封顶 20）。限制：血量 >= 15 时无法使用。 */
        INSTANT_HEAL_5,
        /** 急救包：把血量直接抬到 15。限制：血量 >= 15 时无法使用。 */
        SET_HEALTH_15,
        /** 医疗箱：完全回满。限制：满血无法使用。 */
        FULL_HEAL,
        /** 饮料 / 止痛药：不回血，加饥饿值 + 生命恢复 Buff + 移速加成。 */
        BUFF_ONLY,
        WARM_PAD
    }

    private final Strategy strategy;
    private final int useTicks;
    /** 恢复的饥饿点数（0 = 治疗类，不碰饥饿值）。 */
    private final int foodRestore;
    /** 生命恢复 I 的持续 tick（0 = 不施加）。 */
    private final int regenTicks;
    /** 移速加成倍率（0.10 / 0.20；0 = 无加成）。 */
    private final double speedMultiplier;
    /** 移速加成持续 tick。 */
    private final int speedTicks;

    /**
     * @param strategy        治疗策略
     * @param useSeconds      打药秒数（绷带 2 / 急救包 6 / 医疗箱 8 / 饮料 4 / 止痛药 6）
     * @param foodRestore     恢复饥饿值（能量饮料 2、止痛药 4，其余 0）
     * @param regenSeconds    生命恢复 I 秒数（饮料 30、止痛药 60，其余 0）
     * @param speedMultiplier 完成后的移速加成倍率（饮料 0.10、止痛药 0.20，其余 0）
     * @param speedSeconds    移速加成持续秒数（与 regen 同步 30 / 60）
     */
    public MedicalItem(Properties properties, Strategy strategy, int useSeconds,
                       int foodRestore, int regenSeconds, double speedMultiplier, int speedSeconds) {
        super(properties);
        this.strategy = strategy;
        this.useTicks = useSeconds * 20;
        this.foodRestore = foodRestore;
        this.regenTicks = regenSeconds * 20;
        this.speedMultiplier = speedMultiplier;
        this.speedTicks = speedSeconds * 20;
    }

    /** 打药总时长（tick），{@link MedicationManager} 计时与客户端进度条共用。 */
    public int getUseTicks() {
        return useTicks;
    }

    public Strategy getStrategy() {
        return strategy;
    }

    @Override
    public int getUseDuration(ItemStack stack) {
        return useTicks;
    }

    /** [r241 模块三] 不再是原版长按：不播进食 / 拉弓动画。 */
    @Override
    public UseAnim getUseAnimation(ItemStack stack) {
        return UseAnim.NONE;
    }

    // ------------------------------------------------------------------
    // 右键入口：客户端分支不做任何预测（返回 fail，无动画无起手）；
    // 服务端分支把请求转交状态机——条件校验、起条、同步都在那里。
    // ------------------------------------------------------------------

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide) {
            return InteractionResultHolder.fail(stack);
        }
        if (player instanceof ServerPlayer serverPlayer) {
            return MedicationManager.INSTANCE.begin(serverPlayer, hand, stack);
        }
        return InteractionResultHolder.fail(stack);
    }

    /** 起条前校验：返回 null = 可以打药；返回文案 = 拦截原因（actionbar 提示）。 */
    public String rejectReason(Player player) {
        switch (strategy) {
            case INSTANT_HEAL_5:
            case SET_HEALTH_15:
                // 绷带 / 急救包：血量 >= 15 时无法使用（PUBG 口径）。
                return player.getHealth() >= 15.0F ? "血量不低于 15 点，无法使用" : null;
            case WARM_PAD:
                return player instanceof ServerPlayer p && com.paimeng.battleroyale.game.FrozenMode.tracksTemperature(p)
                        ? null : "暖宝宝只能在极寒对局中使用";
            case FULL_HEAL:
                return player.getHealth() >= player.getMaxHealth() ? "血量已满，无法使用医疗箱" : null;
            case BUFF_ONLY:
            default:
                // 饮料 / 止痛药：任何时候都能喝（PUBG 口径——玩家会满饥饿提前攒 Buff）。
                // 饥饿值满时「回饥饿」这部分效果自然溢出浪费，Buff 照常给。
                return null;
        }
    }

    // ------------------------------------------------------------------
    // 完成结算：由 MedicationManager 在读条走满时调用（打断永远不会走到这里）。
    // ------------------------------------------------------------------

    /** 进度走满后施加效果（服务端主线程）。音效 / 粒子 / 消耗由状态机统一处理。 */
    public void applyEffects(ServerPlayer player) {
        float health = player.getHealth();
        float maxHealth = player.getMaxHealth();
        switch (strategy) {
            case INSTANT_HEAL_5:
                player.setHealth(Math.min(maxHealth, health + 5.0F));
                break;
            case SET_HEALTH_15:
                player.setHealth(Math.min(maxHealth, 15.0F));
                break;
            case WARM_PAD:
                com.paimeng.battleroyale.game.FrozenMode.warm(player, 30, "暖宝宝");
                break;
            case FULL_HEAL:
                player.setHealth(maxHealth);
                break;
            case BUFF_ONLY:
            default:
                break;
        }
        if (foodRestore > 0) {
            // FoodData#eat = 原版进食同款入口：饥饿值 +n（封顶 20），饱和度不加。
            player.getFoodData().eat(foodRestore, 0.0F);
        }
        if (regenTicks > 0) {
            player.addEffect(new MobEffectInstance(MobEffects.REGENERATION, regenTicks, 0));
        }
        if (speedMultiplier > 0.0) {
            SpeedBoostManager.apply(player, speedMultiplier, speedTicks);
        }
    }
}
