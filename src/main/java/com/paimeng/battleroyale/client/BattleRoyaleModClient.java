package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.BattleRoyaleMod;
import com.paimeng.battleroyale.network.AirdropSync;
import com.paimeng.battleroyale.network.DownedSync;
import com.paimeng.battleroyale.network.DownedSyncPayload;
import com.paimeng.battleroyale.network.FlightSync;
import com.paimeng.battleroyale.network.LootPointsSync;
import com.paimeng.battleroyale.network.MapEditorSync;
import com.paimeng.battleroyale.network.MapEditorSyncPayload;
import com.paimeng.battleroyale.network.MapListSync;
import com.paimeng.battleroyale.network.MatchPhaseSync;
import com.paimeng.battleroyale.network.MedicationSync;
import com.paimeng.battleroyale.network.MapListSyncPayload;
import com.paimeng.battleroyale.network.MatchRosterSync;
import com.paimeng.battleroyale.network.TeammatePosSync;
import com.paimeng.battleroyale.network.PingSync;
import com.paimeng.battleroyale.network.ParachuteSync;
import com.paimeng.battleroyale.network.StatsSync;
import com.paimeng.battleroyale.network.TeamSync;
import com.paimeng.battleroyale.network.ZoneSync;
import com.paimeng.battleroyale.network.RedZoneSync;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.LivingEntityFeatureRendererRegistrationCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.renderer.entity.player.PlayerRenderer;
import net.minecraft.world.entity.EntityType;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import com.paimeng.battleroyale.entity.ModEntities;

@Environment(EnvType.CLIENT)
public final class BattleRoyaleModClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        // [BR-MTR2] C-130 不再是实体：没有 EntityRendererRegistry，模型走
        // WorldRenderEvents.AFTER_ENTITIES 的数据驱动渲染（C130WorldRenderer）。
        ModKeyBindings.register();
        EntityRendererRegistry.register(ModEntities.BATTLE_ROYALE_BOT, BattleRoyaleBotRenderer::new);
        EntityRendererRegistry.register(ModEntities.AIRDROP, AirdropEntityRenderer::new);
        // [BR-REDZONE 模块四] 轰炸区炸弹实体渲染（黑色卡通圆球模型）。
        EntityRendererRegistry.register(ModEntities.BOMB, BombEntityRenderer::new);
        // [BR-ROLLBACK] END：按键判定 + 机上镜像坐标锁定（防抽搐核心）。
        // START_CLIENT_TICK 钩子连同 r89 的 sneakKey 槽位操作一起删除——本模组
        // 全生命周期不再触碰原版任何按键的绑定与槽位。
        // [MED-R241 模块二] tick 开始：打药进度走时 + 跳跃 / 切物品拦截（本地零延迟收条并发打断包）。
        ClientTickEvents.START_CLIENT_TICK.register(ClientMedicationState::onTickStart);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // [MED-R241 模块一] 标点维度保险：换维度（淘汰传送 / br leave / 结算弹出）当场清空。
            ClientPingState.tickDimension(client.level);
            ModKeyBindings.tick(client);
            // [BR-PARA-CULL] 开伞玩家包围盒撑大/还原（躲视锥剔除）。
            ClientParachuteState.tick(client);
            // [BR-ZONE] 模块六 3：本地维度保险——毒圈还挂着但世界已经切换
            // （被淘汰传送 / br leave 回大厅）就当场清空，不等服务端下一发 IDLE 包。
            ClientZoneState.expireIfNotIn(client.level == null ? null : client.level.dimension());
            // [BR-REDZONE 模块三] 轰炸区本地过期 + 维度保险：换维度 / 漏收收尾包当场清红圈。
            ClientRedZoneState.tick(client.level);
            // 首次检测到圈外时提前建立毫秒锚点；计时期间不会再读取血量校正。
            ZoneTtkCountdown.tick(client);
            // [BR-AIRDROP-MARK] 空投落点标记 60 秒自毁检查（收包 tick 起算，超 1200 tick 摘除）。
            ClientAirdropState.tick(client);
        });
        ClientPlayNetworking.registerGlobalReceiver(ZoneSync.CHANNEL_ID, (client, handler, buf, sender) -> ClientZoneState.apply(ZoneSync.decode(buf)));
        ClientPlayNetworking.registerGlobalReceiver(TeamSync.CHANNEL_ID, (client, handler, buf, sender) -> ClientTeamState.apply(TeamSync.decode(buf)));
        // [BR-NAMETAG] 本局花名册（uuid→座号）：头顶 NameTag 拼 [N号] 的查表源。
        ClientPlayNetworking.registerGlobalReceiver(MatchRosterSync.CHANNEL_ID,
                (client, handler, buf, sender) -> ClientMatchRoster.apply(MatchRosterSync.decode(buf)));
        // [BR-MINIMAP] 队友坐标快照（每 5 tick 定向同步，小地图 / 全屏地图图标源）。
        ClientPlayNetworking.registerGlobalReceiver(TeammatePosSync.CHANNEL_ID,
                (client, handler, buf, sender) -> ClientTeammatePosState.apply(TeammatePosSync.decode(buf)));
        ClientPlayNetworking.registerGlobalReceiver(StatsSync.CHANNEL_ID, (client, handler, buf, sender) -> {
            var stats = StatsSync.decode(buf);
            client.execute(() -> {
                if (client.getConnection() == handler) ClientStatsState.apply(stats);
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(DownedSync.CHANNEL_ID, (client, handler, buf, sender) -> {
            DownedSyncPayload payload = DownedSync.decode(buf);
            if (payload != null && payload.isClear()) {
                ClientDownedState.clear(payload.playerId());
            } else {
                ClientDownedState.apply(payload);
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(MapEditorSync.OPEN_CHANNEL, (client, handler, buf, sender) -> {
            MapEditorSyncPayload payload = new MapEditorSyncPayload(MapEditorSyncPayload.read(buf));
            client.execute(() -> {
                if (client.screen instanceof MapEditorScreen screen) screen.setMap(payload.map());
                else client.setScreen(new MapEditorScreen(payload.map()));
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(MapEditorSync.MODES_CHANNEL, (client, handler, buf, sender) -> {
            var modes = MapEditorSync.readModes(buf);
            client.execute(() -> {
                if (client.screen instanceof MapEditorScreen screen) screen.setModes(modes);
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(MapEditorSync.ARCHIVES_CHANNEL, (client, handler, buf, sender) -> {
            var entries = MapEditorSyncPayload.readArchives(buf);
            client.execute(() -> {
                if (client.screen instanceof MapEditorScreen screen) {
                    screen.setArchives(entries);
                }
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(MapEditorSync.SELECTION_PAYLOAD, (client, handler, buf, sender) -> {
            boolean present = buf.readBoolean();
            int minX = 0, minZ = 0, maxX = 0, maxZ = 0;
            if (present) {
                minX = buf.readInt();
                minZ = buf.readInt();
                maxX = buf.readInt();
                maxZ = buf.readInt();
            }
            final int fMinX = minX, fMinZ = minZ, fMaxX = maxX, fMaxZ = maxZ;
            client.execute(() -> {
                if (client.screen instanceof MapEditorScreen screen) {
                    screen.setSelection(present, fMinX, fMinZ, fMaxX, fMaxZ);
                }
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(MapListSync.RESPONSE_CHANNEL, (client, handler, buf, sender) -> {
            var maps = MapListSyncPayload.read(buf);
            client.execute(() -> {
                if (client.screen instanceof MapEditorScreen screen) {
                    screen.setSavedMaps(maps);
                }
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(PingSync.SHOW_CHANNEL_ID, (client, handler, buf, sender) -> ClientPingState.add(PingSync.decodeShow(buf)));
        // [MED-R241 模块一] 游戏阶段：进入 WAITING / ENDED（含新一局 PREPARING 兜底）彻底清标点。
        ClientPlayNetworking.registerGlobalReceiver(MatchPhaseSync.CHANNEL_ID, (client, handler, buf, sender) -> {
            var phase = MatchPhaseSync.decode(buf);
            client.execute(() -> ClientPingState.onMatchPhase(phase));
        });
        // [MED-R241 模块二] 打药状态：op=1 起条（总时长 + 物品名），op=2 收条（完成 / 打断）。
        ClientPlayNetworking.registerGlobalReceiver(MedicationSync.STATE_CHANNEL, (client, handler, buf, sender) -> {
            MedicationSync.State state = MedicationSync.decode(buf);
            if (state == null) {
                return;
            }
            client.execute(() -> {
                if (state.start()) {
                    ClientMedicationState.start(state.totalTicks(), state.label(), state.mode());
                } else {
                    ClientMedicationState.stop();
                }
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(LootPointsSync.CHANNEL_ID, (client, handler, buf, sender) -> {
            LootPointsSync.Payload payload = LootPointsSync.decode(buf);
            client.execute(() -> ClientLootPointsState.apply(payload));
        });
        // [BR-FLIGHT] 航线端点同步：收到后缓存到 ClientFlightState，地图每帧只读本地缓存。
        ClientPlayNetworking.registerGlobalReceiver(FlightSync.ROUTE_CHANNEL, (client, handler, buf, sender) -> {
            FlightSync.Payload payload = FlightSync.decode(buf);
            client.execute(() -> ClientFlightState.apply(payload));
        });
        // [BR-MTR2] 服务端每 tick 的权威进度：纯函数对表/软校正的唯一数据源
        // （替代实体追踪包）。回主线程取 world time 作为锚定时基，与渲染同一纪元。
        ClientPlayNetworking.registerGlobalReceiver(FlightSync.TICK_CHANNEL, (client, handler, buf, sender) -> {
            long serverTime = buf.readLong();
            int progressTicks = buf.readInt();
            client.execute(() -> ClientFlightState.applyTick(
                    serverTime, progressTicks, client.level == null ? 0L : client.level.getGameTime()));
        });
        // C2：小地图 Tile 缓存（S2C 接收 + 按需请求），本轮只存数据不参与渲染。
        ClientMapCache.registerClient();
        TdmTerminalScreen.register();
        MatchBeaconScreen.register();
        var ammoChannel = com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat.CHANNEL;
        ClientPlayNetworking.registerGlobalReceiver(ammoChannel, (client, handler, buf, sender) -> {
            var dimension = buf.readBoolean() ? buf.readResourceLocation() : null;
            client.execute(() -> com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat.clientState(dimension));
        });
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
                com.paimeng.battleroyale.game.mode.TaczTdmAmmoCompat.clientState(null));
        // [BR-AIRDROP-MARK] 空投落点标记：增（投放瞬间精确 X/Z）/ 删（舔光销毁）/ 全清（对局结束）。
        // 收包时记录当下客户端世界 tick，作为 60 秒自毁的起点（见 ClientAirdropState.tick）。
        // [BR-REDZONE 模块三] 轰炸区状态：收包回主线程写入 ClientRedZoneState（地图红圈数据源）。
        ClientPlayNetworking.registerGlobalReceiver(RedZoneSync.CHANNEL_ID, (client, handler, buf, sender) -> {
            RedZoneSync.Payload payload = RedZoneSync.decode(buf);
            client.execute(() -> ClientRedZoneState.apply(payload, client.level));
        });
        ClientPlayNetworking.registerGlobalReceiver(AirdropSync.CHANNEL_ID, (client, handler, buf, sender) -> {
            AirdropSync.Payload payload = AirdropSync.decode(buf);
            client.execute(() -> ClientAirdropState.apply(payload,
                    client.level == null ? null : client.level.dimension(),
                    client.level == null ? 0L : client.level.getGameTime()));
        });
        // [BR-PARA-SYNC] 服务端按 UUID 广播开伞状态，所有玩家客户端都能独立渲染。
        ParachuteSync.registerClient();
        TdmTeleportEffectRenderer.register();
        AssaultObjectiveRenderer.register();
        AssaultSoundClient.register();
        // [BR-MTR2] C-130：数据驱动世界渲染（实体管线已整体删除）。
        WorldRenderEvents.AFTER_ENTITIES.register(C130WorldRenderer::render);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(ZoneWallRenderer::render);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(PingRenderer::render);
        FrozenHud.register();
        HudRenderCallback.EVENT.register(StatsHudRenderer::render);
        HudRenderCallback.EVENT.register(DownedHudRenderer::render);
        HudRenderCallback.EVENT.register(ZoneTtkHudRenderer::render);
        HudRenderCallback.EVENT.register(TeamHudRenderer::render);
        HudRenderCallback.EVENT.register(MapHudRenderer::render);
        // [MED-R241 模块二] 打药进度条（快捷栏上方居中）。
        HudRenderCallback.EVENT.register(MedicationHudRenderer::render);
        // [BR-PARA] 跳伞降落伞：纯视觉，Fabric 原生 feature 注册回调。
        // 1.18.2 的 fabric-rendering-v1 自带 LivingEntityFeatureRendererRegistrationCallback，
        // 它在原版造好 PlayerRenderer 之后回调（反编译 MixinEntityRenderers
        // #createPlayerEntityRenderer 可见，EntityType.PLAYER 会触发），内部用的就是
        // 官方 LivingEntityRenderer features accessor —— 所以本工程一行渲染 Mixin 都不写，
        // 既不注入 PlayerRenderer#render，也不需要自己的 Accessor Mixin。
        LivingEntityFeatureRendererRegistrationCallback.EVENT.register(
                (entityType, entityRenderer, registrationHelper, rendererContext) -> {
                    if (entityType == EntityType.PLAYER
                            && entityRenderer instanceof PlayerRenderer playerRenderer) {
                        registrationHelper.register(new ParachuteFeatureRenderer(playerRenderer));
                    }
                });
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.registerGlobalReceiver(
                com.paimeng.battleroyale.match.RoomManager.CHANGE, (client,handler,buf,reply)->client.execute(()->{
                    ClientZoneState.clear(); ClientRedZoneState.clear(); ClientAirdropState.clear();
                    ClientTeamState.clear(); ClientMatchRoster.clear(); ClientTeammatePosState.clear();
                    ClientStatsState.clear(); ClientDownedState.clear(); ClientPingState.clear();
                    ClientMedicationState.stop(); ClientLootPointsState.clear(); ClientFlightState.clear();
                    ClientParachuteState.clear(); ClientMapCache.roomChanged();
                }));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            try {
                ClientZoneState.clear();
                ClientRedZoneState.clear();
                ClientTeamState.clear();
                ClientMatchRoster.clear();
                ClientTeammatePosState.clear();
                ClientStatsState.clear();
                ClientDownedState.clear();
                ClientPingState.clear();
                // [MED-R241 模块二] 断线：本地打药进度条一并收掉。
                ClientMedicationState.stop();
                ClientLootPointsState.clear();
                ClientFlightState.clear();
                ClientParachuteState.clear();
                // [BR-AIRDROP-MARK] 断线：未过期落点标记一并清空。
                ClientAirdropState.clear();
                MapThumbnailGenerator.clear();
                ClientMapCache.clear();
            } catch (Throwable t) {
                BattleRoyaleMod.LOGGER.warn("客户端断线时清理副本和 HUD 状态失败", t);
            }
        });
        PingClient.register();
        BattleRoyaleMod.LOGGER.info("[{}] 客户端地图编辑器与原有 HUD/同步已挂载", BattleRoyaleMod.MOD_ID);
    }
}
