package com.paimeng.battleroyale.mixin;

import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * [BR-NET-连接] 暴露 {@code ServerLoginPacketListenerImpl.connection}。
 *
 * <p>登录阶段（还没进服务器）拿不到玩家对象，只能从这个连接对象上取远端地址；
 * 该字段在 1.20.1 的官方映射里是包内可见，模组包访问不到，所以用 accessor 读一下。
 * 纯诊断用，不参与任何逻辑。
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public interface ServerLoginListenerAccessor {
    @Accessor("connection")
    Connection battleroyale$getLoginConnection();
}
