# Paimon's Battle Royale（派蒙的大逃杀）

Minecraft **1.20.1 / Fabric** 大逃杀玩法模组：在原版服务器里跑一整局「跳伞—搜物资—毒圈收缩—吃鸡」，
并在同一套房间/地图框架上长出了 **经典大逃杀、极寒、团队竞技（TDM）** 三种对战模式，
自带地图编辑器、全屏小地图、空投、击倒救援、人机、武器终端商店与差异化淘汰播报。

- 模组 ID：`battleroyale` ｜ 包名：`com.paimeng.battleroyale`
- 当前版本：`1.0.0-r288` ｜ 本仓库为自 1.18.2 版移植而来的 1.20.1 分支
  （旧版完整工程保留在 `port-from/` 作参照，不参与编译）

## 特性一览

### 对局流程
状态机驱动：`WAITING（大厅）→ PREPARING（准备）→ FLIGHT（航线）→ RUNNING（正局）→ ENDED（结算）→ RESETTING（清场）`。
每局在独立游戏维度 `battleroyale_game:<地图ID>` 中进行，支持多房间并行、互不串扰；
主世界只作大厅，比赛区块通过复制/动态加载（MTR）方案注入，局末自动清理、背包按原槽位返还。

### 三种模式
- **经典大逃杀**：缩圈（多阶段毒圈 + 蓝色能量墙）、空投、死亡宝箱、吃鸡播报。
- **极寒**：失温机制、暖宝宝/炭烤猪排等御寒物资、专属 HUD 与生物群系渲染。
- **团队竞技（TDM）**：红蓝阵营对推、武器自选终端 + 物资商店、无限备弹但正常换弹
  （与 TaCZ 枪包软兼容，通过 mixin 注入弹匣/备弹逻辑，不装 TaCZ 也能进游戏）、
  传送法阵死亡/复活特效、连杀播报（二连至超神）与复用经典淘汰播报的团队/个人计分。

### 通用系统
- 跳伞与 C-130 运输机航线（数据驱动渲染）；
- 队伍系统、头顶队友编号、聊天框快捷消息面板（预设消息，只发队伍频道）、V 键标点（标记地点/敌人）；
- 地图编辑器与绘制工具（选区、出生岛、物资点、物资箱、红蓝出生点等）；
- 医疗物资（绷带、急救包、医疗箱、能量饮料、止痛药、自救器）与击倒救援；
- 人机（Bot）填充与击杀计分；模式包（modepack）热加载。

## 安装

| 依赖 | 版本 |
| --- | --- |
| Minecraft | 1.20.1 |
| Fabric Loader | ≥ 0.15.11 |
| Fabric API | ≥ 0.92.2+1.20.1 |
| Java | 17+ |
| TaCZ（可选） | 装上即启用 TDM 弹药/换弹兼容，不装不影响其余功能 |

把 `build/libs` 下最新的 `mod_db9c124e-*.jar` 与 Fabric API 一起放进 `mods` 文件夹。
**服务端和玩家客户端都要安装**本模组才有完整效果（飞机渲染、HUD、地图、标点均在客户端）。

## 常用指令

根指令为 `/paimengmods`，下分玩家支 `br`（无需权限）与管理支 `manager`（需 OP2）。

**玩家指令 `/paimengmods br …`**

| 指令 | 作用 |
| --- | --- |
| `join [mapId]` / `leave` | 报名进图 / 退出排队 |
| `rooms` | 查看当前房间 |
| `team create / invite / accept / deny / leave / list` | 大厅队管理 |
| `team hh <消息>` / `join` / `approve` / `reject` / `kick` / `transfer` | 招募广播与队伍审批 |
| `modepack list`（`reload` 需权限） | 模式包列表 / 重扫 |

**管理员指令 `/paimengmods manager …`**

| 指令 | 作用 |
| --- | --- |
| `gui` | 打开地图编辑器 |
| `start [roomId]` / `stop [roomId]` / `stopall` | 强制开局 / 停房 / 停全部 |
| `add_map <mapId> <名称>` / `select pos1 / pos2` | 导入地图、选区取点 |
| `enter <归档名>` / `leave` | 进出地图归档编辑世界 |

## 开发指南

### 构建环境

- Minecraft 1.20.1 + Fabric Loom 1.10.5，Yarn mappings `1.20.1+build.10`；
- Java 17 编译运行，Gradle 8.x，Fabric API `0.92.6+1.20.1`；
- 版本与依赖统一由根目录 [`gradle.properties`](gradle.properties) 管理，请勿随意升版。

```bash
# 编译（产物在 build/libs/）
gradle build
```

首次构建会下载 Minecraft 与映射依赖，需要网络；之后走本地 Gradle 缓存。

### 目录结构

```
src/main/java/com/paimeng/battleroyale/
├── BattleRoyaleMod.java      # 服务端主入口（客户端入口见 client/BattleRoyaleModClient）
├── game/                     # 对局核心：状态机(GameManager/GamePhase)、毒圈、空投、
│   └── mode/                 #   死亡宝箱、救援、人机、播报……；mode/ 为对战模式实现
│   │                         #   （TeamDeathmatch、FrozenMode、终端商店、TACZ 兼容等）
├── map/                      # 地图体系：GameMap、MapManager、维度与区块复制、
│                             #   MTR 运行时加载、地图编辑器会话
├── match/                    # 多房间：MatchRoom / RoomManager / 排队
├── team/                     # 大厅队与本局 MatchTeam
├── item/                     # 医疗物资、御寒物资、地图绘制工具
├── entity/ · zone/           # 实体（伞、特效等）、毒圈几何与收缩
├── command/                  # /paimengmods（br 玩家支 / manager 管理支）指令树
├── network/                  # 自定义事件总线与 C2S/S2C 报文
├── client/                   # HUD、小地图、C-130 渲染、传送特效、编辑器 GUI、按键绑定
├── config/ · util/           # 播报存储、模式存储、工具类
└── mixin/                    # 对原版与 TaCZ 的注入点

src/main/resources/
├── fabric.mod.json           # 模组元数据（入口、依赖）
├── battleroyale.mixins.json            # 常规 mixin 集
├── battleroyale.tacz.mixins.json       # TaCZ mixin 集（required=false，软依赖）
├── assets/battleroyale/      # 模型、贴图、lang（zh_cn / en_us）
└── data/battleroyale/        # 伤害类型、战利品表
```

### 约定与坑

1. **注册方块实体**用 `FabricBlockEntityTypeBuilder.create(...).build()`，不要直接调 Yarn 暴露的私有工厂类型。
2. **TaCZ 兼容一律走 mixin 且保持软依赖**：`battleroyale.tacz.mixins.json` 的 `required` 必须为 `false`，
   注入前用 `TaczTdmAmmoCompat` 一类开关判断「是否在 TDM 房间」，避免影响非对局玩家和其他模式。
3. **多房间隔离**：所有对局状态按 `MatchRoom` 存放，禁止往静态全局字段塞玩家会话；播报/HUD 报文只发给同房间成员。
4. **新增文案**同时补 `zh_cn.json` 与 `en_us.json`，键前缀 `item.battleroyale.` / `block.battleroyale.` / `gui.battleroyale.`。
5. 地图维度为 `battleroyale_game:<地图ID>`，局末会分批删除比赛区块文件；改动区块复制逻辑务必保留清场路径，防止存档膨胀。
6. 移植期间行为以 `port-from/`（1.18.2 原版工程）为准：任何玩法差异先对照旧实现再动代码。

## AIGC 声明

本模组的开发过程使用了 AI 辅助生成（AutoMods 平台）：

- **代码**：模组主体由 AI 与作者协作生成、移植和调试，AI 生成的代码已经过人工审阅与编译验证；
- **美术**：部分贴图与模型（如武器自选终端、UI 图标、预览图等）由 AI 图像模型生成或辅助绘制；
- **文本**：游戏内中文文案、播报语句由 AI 起草并经人工校对。

成品 jar 及其源码可自由用于个人学习与私服；二次分发请注明来源并保留本声明。

## 许可

见 [LICENSE](LICENSE)。
