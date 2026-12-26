package com.paimeng.battleroyale.game.mode;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.Collection;
import java.util.Optional;

/** TACZ 是可选依赖；用公开构造接口按实际枪械数据初始化，而不是手填开火模式。 */
final class TaczTerminalGuns {
    private TaczTerminalGuns() {}

    static boolean isGun(ItemStack stack) throws ClassNotFoundException {
        return Class.forName("com.tacz.guns.api.item.IGun").isInstance(stack.getItem());
    }

    static ItemStack build(ItemStack configured) throws ReflectiveOperationException {
        Class<?> gun = Class.forName("com.tacz.guns.api.item.IGun");
        ResourceLocation id = (ResourceLocation) gun.getMethod("getGunId", ItemStack.class).invoke(configured.getItem(), configured);
        Class<?> api = Class.forName("com.tacz.guns.api.TimelessAPI");
        var index = ((Optional<?>) api.getMethod("getCommonGunIndex", ResourceLocation.class).invoke(null, id)).orElse(null);
        if (index == null) return ItemStack.EMPTY;
        Object data = index.getClass().getMethod("getGunData").invoke(index);
        var modes = (Collection<?>) data.getClass().getMethod("getFireModeSet").invoke(data);
        if (modes.isEmpty()) return ItemStack.EMPTY;
        Class<?> builder = Class.forName("com.tacz.guns.api.item.builder.GunItemBuilder");
        Class<?> mode = Class.forName("com.tacz.guns.api.item.gun.FireMode");
        Object result = builder.getMethod("create").invoke(null);
        builder.getMethod("setId", ResourceLocation.class).invoke(result, id);
        Object chosen = modes.iterator().next();
        Object requested = gun.getMethod("getFireMode", ItemStack.class).invoke(configured.getItem(), configured);
        if (modes.contains(requested)) chosen = requested;
        builder.getMethod("setFireMode", mode).invoke(result, chosen);
        // 默认配一匣已装填弹药；不改变背包里的弹药，也不假设自定义枪包的容量。
        builder.getMethod("setAmmoCount", int.class).invoke(result, data.getClass().getMethod("getAmmoAmount").invoke(data));
        ItemStack built = (ItemStack) builder.getMethod("build").invoke(result);
        if (built.isEmpty()) return ItemStack.EMPTY;
        if (configured.hasTag() && built.hasTag()) built.setTag(configured.getTag().copy().merge(built.getTag()));
        built.setCount(configured.getCount());
        return built;
    }
}
