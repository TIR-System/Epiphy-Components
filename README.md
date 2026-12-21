<img align="right" width="184" alt="Epiphy" src="docs/epiphy-emblem-a.png">

# Epiphy

**Epiphy 是面向 Minecraft 的模块化视听与服务端基础设施框架。** 模组开发者和整合包作者可以按需选装二维界面、三维渲染、空间音频和世界编辑模块。服主可以管理权限、调度作业并查看运行诊断。

[English](README_EN.md) · [发行版本](https://github.com/TIR-System/Epiphy-Components/releases) · [兼容性](#兼容性与生命周期) · [安装](#安装) · [贡献与反馈](#贡献与反馈)

<br clear="right">

| 阅读方向 | 直接访问 |
| --- | --- |
| 使用与部署 | [功能概览](#功能概览) · [部署方式](#部署方式) · [指令与控制台](#指令与控制台) · [Studio 编辑与导出](#studio-编辑与导出) |
| 模组与脚本开发 | [V7 声明式 API](#v7-声明式-api) · [数据包与热重载](#加载入口与热重载) · [Kotlin / Java 示例](#示例-1kotlin--java-强类型-api) · [KubeJS 示例](#示例-2kubejs-脚本) |
| 受管对象模型 | [EOM 是什么](#eom受管对象模型与-mixin-治理) · [受管 Mixin 示例](#最小示例受管-mixin) · [EOM 使用手册](docs/eom-guide-and-examples.md) |
| 工程与架构 | [模块拓扑](#架构一览) · [控制总线规范](docs/control-bus-architecture-proposal.md) · [构建与门禁](#构建与自动化门禁) · [演进规划](docs/next-stage-evolution-roadmap.md) · [GUI 规划](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md) |
| 项目协作 | [报告问题](#报告问题) · [贡献指南](CONTRIBUTING.md) · [AI 协作宪章](AGENTS.md) · [工程宪章](.agent/rules/epiphy-engineering-charter.md) · [交接说明](README-LLM.md) |
| 授权与署名 | [作者与许可证](#作者与许可证) · [整合包与服主须知](#给整合包使用者玩家与服主) · [模组开发者须知](#给其他-mod-制作者) · [RAL 1.6](LICENSE.md) · [生态附加条款](LICENSE-ECO-MC.md) |

## 兼容性与生命周期

| Minecraft 版本 | 加载器 | 支持范围 |
| --- | --- | --- |
| 1.20.1 | Forge（LexForge）47.2.20+ | 当前实现。本文的安装要求、构建步骤和示例以此版本为准。 |
| 后续版本 | NeoForge、Fabric | 后续版本将面向这两个平台开发。具体版本和依赖以相应发行说明为准。 |
| 后续版本 | LexForge | 不再适配。当前 1.20.1 版本的支持范围不受影响。 |

当前 Forge 构建不能直接用于 NeoForge 或 Fabric。跨加载器转译环境不属于原生适配。

**KubeJS 集成**　脚本可调用 Epiphy 的原生接口。如无特殊情况，这项支持将持续到 KubeJS 不再是新版 Minecraft 的主要脚本工具为止。

**旧脚本版**　完全由 KubeJS 脚本实现的 Epiphy 已停止维护，归档于 `legacy-kubejs` 分支（标签 `v6.3.0-kubejs-eol`）。旧脚本版与原生模组不能共存。降级后，旧版可能无法读取新数据。

<details>
<summary>当前获取方式与未来五级发行渠道制度</summary>

**当前阶段说明**：本项目尚未对外发布过任何公开版本（GitHub Releases 目前暂无发行包，也尚未启用自动生成构建产物的 CI 工作流）。现阶段唯一获取方式为克隆本仓库并按[构建与自动化门禁](#构建与自动化门禁)在本地自行构建。`gradle.properties` 中的 `0.1.0-alpha.1` 为内部开发测试惯用标识，历史标签 `v6.3.0-kubejs-eol` 用于归档旧纯脚本版。

下表描述面向后续公开发行的五级渠道制度，完整规则见[贡献指南](CONTRIBUTING.md)。

| 发版渠道 | 版本 / Tag 形态 | 适用对象与兼容预期 |
| :--- | :--- | :--- |
| **稳定版 (`Release` / `Stable`)** | `X.Y.Z` / `vX.Y.Z` | 面向普通玩家、公开整合包与生产服务器；通过全量门禁与核心路径实机核验，稳定面契约向后兼容 |
| **发布候选版 (`RC` / `Pre-release`)** | `X.Y.Z-rc.N` | 面向准备升级的整合包作者与最终核验者；特性已冻结，仅修严重缺陷 |
| **公测版 (`Beta`)** | `X.Y.Z-beta.N` | 面向尝鲜整合包作者与协助测试的玩家；大阶段核心功能已成型并过自动化门禁，实验面可按反馈调整 |
| **早期内测版 (`Alpha`)** | `X.Y.Z-alpha.N` | 面向开发者与早期内测者；经节点筛选与基础冒烟，**比 `Nightly Build` 稍安全**，无向后兼容承诺，使用前请备份 |
| **每日构建 (`Nightly Build`)** | `X.Y.Z-nightly.<日期>.<sha>` | 面向核心开发者与高阶测试者；规划在启用发布流水线后随 `main` 主干产出快照（当前未启用，请直接本地构建），**无稳定性、兼容性与数据可读承诺**，使用前务必备份存档与 `epiphy-data/` |

</details>

## 功能概览

- **二维界面** · `epiphy-surface2d`　绘制 HUD、弹幕和富文本，叠加容器槽位信息，提供世界悬浮面板、控制台与 Studio。
- **三维渲染** · `epiphy-fx3d`　为物品添加材质、着色器和程序化网格，在世界空间批量绘制圆环、球壳、螺旋等图元。
- **空间音频** · `epiphy-audio`　将声源绑定至方块或实体，控制距离衰减和原版音乐避让，支持外部 WAV、OGG、MP3、FLAC 音频。
- **世界作业** · `epiphy-worldops`　在服务端按预算分批处理流体、替换方块、生成地表轮廓、开挖地形及放置结构。

**公共服务**　`epiphy-core` 负责存储、网络、资源分发、方块追踪和诊断。`epiphy-bus` 提供权限管理、配额和审计。模块依赖见[架构一览](#架构一览)。

**[受管对象模型（EOM）](#eom受管对象模型与-mixin-治理)**　当多个模块修改同一个方法时，EOM 记录哪些注入点可以生效、哪些被排除，以及作出决定的原因。

## 安装

### 环境要求

| 依赖 | Minecraft 1.20.1 构建要求 |
| --- | --- |
| 运行环境 | Java 17、Forge 47.2.20 或更高的 1.20.1 版本 |
| 必需前置 | Kotlin for Forge `[4.12.0, 5)`（4.12.0 及以上且小于 5.0）、Sinytra MixinBooster 0.1.3+ |
| 随包提供 | MixinExtras |
| 可选联动 | KubeJS 2001.6.5+、ModernUI、Curios API |

### 部署方式

将必需前置与下列**一种**部署方案的文件放入游戏实例的 `mods/` 目录。

| 方案 | 文件 | 适用范围 |
| --- | --- | --- |
| 聚合安装 | `epiphy-<版本>-bundle.jar` | 内含受控底座与全部四个功能模块。 |
| 分模块安装 | `epiphy-<版本>-core-bus.jar` + 所需功能模块 | 保留控制总线、权限管理和审计，按需选择功能。 |
| 精简安装 | `epiphy-<版本>-core-lite.jar` + 所需功能模块 | 不含控制总线，无法使用其细粒度授权与治理功能。 |

`core-bus` 与 `core-lite` 共用模组 ID `epiphy`，不能同时安装。两个底座及聚合包均已内置 EOM（`epiphy-object-model`）的全部运行期与编译核类，游戏实例的 `mods/` 目录无需额外放入 `object-model` 构件。独立的 `epiphy-<版本>-object-model.jar` 面向脱离 Minecraft / Forge 环境的纯 Java 17 外部工程、注解处理器或离线检视工具。

### 按角色快速上手（安装后三步闭环）

| 你的角色 | 1. 首次确认与最小操作 | 2. 停止、撤销与恢复 | 3. 进阶编排与常用目录 |
| --- | --- | --- | --- |
| **普通玩家** | 按 <kbd>Num Lock</kbd> 打开控制台查看概览健康状态与隐私遮罩；在「组件设置」调节客户端渲染和音频上限。 | 遇到持续弹幕或音效时，可用 `/epiphy surface2d clear`、`/epiphy audio stopall` 停止本地表现。 | 客户端本地音频缓存位于 `<gameDir>/epiphy-data/client-asset-cache/`（256 MB LRU 自动清理）。 |
| **整合包作者** | 执行 `/epiphy surface2d studio` 打开创作台调整参数并现场试播，复制导出的 V7 JSON 或 KubeJS 片段。 | 按能力目标独立管理草稿会话；常规保存与「保存并退出」均执行同名/跨目标覆盖确认，导入剪贴板先展示逐字段差异预览再确认应用。 | 草稿目录：`epiphy-data/studio-drafts/`；本地音频别名：`epiphy-data/local-audio-aliases.json`；数据包清单：`data/<ns>/epiphy_v7/*.json`。 |
| **服务器管理员** | 执行 `/epiphy debug` 与 `/epiphy worldops status` 核对子系统自检及活动作业；用 `/epiphy auth` 分配细粒度作用域。 | 单项停止用 `/epiphy worldops cancel <jobId>`，全部取消需先执行 `cancel all` 预热并在 60 秒内执行 `cancel all confirm`（`cancel abort` 清除待确认）；回滚默认保护后续改动（`/epiphy worldops undo <jobId> [safe\|force]`）。 | 世界权限与撤销墓碑：`epiphy-data/worlds/<slug>/`；服务端下放音源放入 `epiphy-data/shared-assets/`。 |
| **模组开发者** | 阅读 [V7 声明式 API](#v7-声明式-api) 与 [最小受管 Mixin 示例](#最小示例受管-mixin)，用 `./gradlew check build` 跑通本地门禁。 | 注入点异常达阈值后由方法级熔断器自动旁路，可在控制台「注入拓扑」检视决策树或二次确认复位槽位。 | 详阅 [EOM 使用手册](docs/eom-guide-and-examples.md) 与 [控制总线架构规范](docs/control-bus-architecture-proposal.md)。 |

> [!IMPORTANT]
> **升级前请同时备份世界存档和游戏目录下的 `epiphy-data/`。** 权限、授权撤销记录和世界关联信息保存在存档目录之外。只复制世界目录无法保留完整的运行环境。

## 指令与控制台

指令以 `/epiphy` 为根节点。可用子命令取决于已安装模块和执行者权限。控制台与 Studio 需要客户端安装 `epiphy-surface2d`。

| 入口 | 用途 |
| --- | --- |
| `/epiphy help` | 查看命令帮助与参数。只读状态查询条目点击后直接执行；涉及停止、清空或批量取消的写操作仅预填到聊天框待确认。 |
| <kbd>Num Lock</kbd> 或 `/epiphy surface2d panel` | 打开控制台，查看模块配置、注入拓扑和诊断信息。快捷键可在游戏设置中修改。 |
| `/epiphy surface2d studio [targetId]` | 打开独立编辑器。例如 `/epiphy surface2d studio surface2d.hud` 直接进入 HUD 编辑页。 |
| `/epiphy worldops list`、`/epiphy worldops status` | 查询活动作业及调度器状态（远程多人服无本地内置服务端实例，控制台面板会标注为远端未知，请以此指令查询服务端真实计数）。 |

<details>
<summary>子命令与拓扑检视</summary>

指令使用 `V7FlatSpecParser` 解析扁平参数，支持 Tab 补全。

- **授权与诊断**　`auth` 管理权限阀授权、撤销墓碑、按名授权待确认令牌及 `AUTHORIZED` 细粒度授权（运行期裁决 `AccessDecision` 返回布尔 `allowed`）。`debug` 提供 `log` 和 `renderperf`。
- **视听效果**　`surface2d`（别名 `danmaku`）、`fx3d` 和 `audio` 分别管理二维界面、三维特效和音频。
- **世界作业**　`purge`、`sweep`、`replace`、`contour`、`carve` 和 `structure` 用于修改世界。`cancel` 停止作业，`undo` 请求回滚。

控制台拓扑图展示 EOM 注入链和同一宿主上的 Mixin。可拖动、隐藏或恢复节点，展开检视器查看模组来源与方法信息。检视器支持五级来源识别，通过 ASM 读取方法信息，无需加载目标类。

</details>

> [!WARNING]
> **世界作业会直接修改服务端方块。** `WorldOpsUndoJournal` 驻留在服务端内存中，受单任务记录条数与归档队列数量双重硬上限约束（超出条数上限后标记截断并停止继续追加，进程重启或世界卸载后内存日志全部清空）。生产写入内核统一记录 `oldState -> expectedNewState` 状态对（仅涵盖 `BlockState`，不含完整 `BlockEntity` NBT，默认保护策略跳过容器方块）：回滚默认采用 `SKIP_MODIFIED` 冲突保护策略——若某个方块在作业写入后又被玩家或外部逻辑修改，回滚会保留玩家的后续方块并将该冲突项留在紧缩日志中（状态报告为 `PARTIAL_CONFLICT`）；仅当管理员显式执行 `/epiphy worldops undo <jobId> force`（或 V7 `params.force=true`、`EpiphyWorldOps.undoJob(jobId, true)`）时，才按 `FORCE_OVERWRITE` 强制写回初始状态。分帧作业中途取消时，已写入部分会归档到撤销队列；未加载区块项会紧缩保留待区块加载后重试。执行大范围批量作业前请先备份世界存档。

### Studio 编辑与导出

**草稿冲突**　如果确认覆盖前另一位编辑者再次保存，Studio 会重新提示。要保留双方修改，请另存为副本。删除时若列表中的版本已过期，Studio 会停止删除并刷新列表。

独立编辑器 `EpiphyStudioScreen` 提供参数编辑（含单行光标/选区/撤销与滑块数值直输、窄屏 320/454 响应式折叠与溢出菜单）、二维画布、三维示意预览和三源音频试听（原版/模组注册音效、客户端本地音频及别名、OP 门控服务端 `shared-assets/` 共享音频，支持 `falloff=custom` 非单调自定义衰减曲线拖拽）。复制导出文本本身不会在世界中执行操作。

#### 八大目标导出、回填与保真范围矩阵

不支持的格式在界面中返回空内容、自动切至首个可用格式页，并在预览框给出具体原因；点击顶栏「导入剪贴板」会先打开**导入前逐字段差异预览模态框**（展示匹配目标、每个变更字段的 `旧值 -> 新值` 与默认重置标记，支持在预览窗内实时切换 **`REPLACE`（未提及字段重置回默认值）** 与 **`MERGE`（保留未提及的当前值）** 对比，确认后才回填会话），对只读查询指令（如 `status`、`list`、`presets`）、`cancel all` 或越界/未知操作显式拒绝且保留原表单不变。

| 编辑目标 | 操作 (`op`) | 可导出格式 | 可剪贴板导回格式 | 保真范围与示意限制 |
| --- | --- | --- | --- | --- |
| `surface2d.hud` | `push` / `patch` / `close` | `push`：V7、`define`、扁平指令、KubeJS<br>`patch` / `close`：V7、扁平指令、KubeJS | 同左全部已导出格式 | 保留画布位置、锚点、缩放、旋转角、模板、轨道与淡出样式 |
| `surface2d.block` | `bind` / `unbind` | V7、KubeJS (`upsertV7Program`) | V7、KubeJS | 静态方块绑定无聊天栏扁平指令与 `define` 预设 |
| `fx3d.world` | `push` / `patch` / `stop` | `push`：4 种格式全支持<br>`patch`：V7、KubeJS (`patchNear`)<br>`stop`：V7、扁平指令、KubeJS (`stopNear`) | 同左全部已导出格式 | 保留图元、半径、高度、角速度、混合模式与透视标记 |
| `fx3d.point_instance` | 预设声明 | `define` 预设、KubeJS (`upsertV7Program`) | `define` 预设、KubeJS | 导出上限 64 实例；3D 微缩视口超过 24 实例时按 24 采样渲染并显式标注 `24/N` 简化比例 |
| `fx3d.item` | `bind` / `unbind` | V7、KubeJS (`upsertV7Program`) | V7、KubeJS | 保留目标物品、流派、像素归一化几何参数（`px@16`）、颜色与自发光 |
| `audio.field` | `play`（固定坐标 / 相对 `~ ~ ~` / 全局 2D）、`bind`、`unbind`、`stop` | `play` 固定坐标：V7、`/epiphy audio pos`、`EpiphyAudio.at`（共享同一维度与坐标）<br>`play` 相对 `~ ~ ~`：扁平指令与 KubeJS（静态 V7 禁用并提示原因）<br>`play` 全局 2D / `stop`：V7、扁平指令、KubeJS<br>`bind` / `unbind`：V7、KubeJS | 同左全部已导出格式 | 非默认维度与精确坐标、自定义衰减曲线 `curvePoints` 三向无损往返；带偏移相对坐标（如 `~5`）或隐式维度 `at <x y z>` 导入时显式拒绝 |
| `world.ops` | `purge_fluid`、`sweep_fluid`、`replace_blocks`、`surface_contour`、`carve`、`place_structure`、`cancel`、`undo` | V7、`/epiphy worldops` 扁平指令、`EpiphyWorldOps.*` KubeJS（无 `define`） | V7、扁平指令、KubeJS | 完整保留轮廓 `width` / `thickness`、结构 `rotation`（0/90/180/270°）与 `snap`、64 位 `Long` `jobId` 及 `undo` 冲突策略 `forceUndo`（默认 `SKIP_MODIFIED` vs `force` 强制覆盖）；3D 视口标注示意范围、结构原点/朝向及取消/撤销任务摘要 |
| `object_model` | `register` / `revoke` | V7、KubeJS (`upsertV7Program`) | V7、KubeJS | 保留 `target` 单元 ID、`targetPoint`、`scope`、`intrusiveness`、仲裁优先级与 `presetRedirects` |

**草稿箱、部分保存与故障隔离恢复**：
- **草稿管理**：Studio 按每个 `targetId` 独立维护编辑会话（各自持有参数表、草稿标题、已载入草稿标识与未保存脏状态），草稿保存在 `<gameDir>/epiphy-data/studio-drafts/` 且内部安全 ASCII 文件名与中文/Unicode 显示标题分离；常规保存与退出时的「保存并退出」共享同一套同名及跨目标覆盖冲突保护（遇到未关联同名文件或跨目标草稿时定位至对应目标要求显式确认或「另存为」副本，不静默强制覆盖，也不会误清其他目标的未保存状态），删除后支持立即恢复最近一次删除项。
- **配置保存诊断**：控制台保存多模块配置时逐模块跟踪落盘状态；若个别 `.toml` 写入失败，界面会保留未保存草稿标记，区分已同步的内存态与失败的磁盘文件并支持直接重试。
- **故障隔离（`FAULT_QUARANTINED`）与恢复**：当底座握手异常或核心存储检出 `.corrupt.lock` 进入故障只读隔离态时，服务端指令仅放行控制台/管理员的只读诊断查询（`help`、`debug status/checks`、`auth list/scopes/where`、`*.status`），拦截一切写操作、命令方块与自动化代调；Studio 同步锁定全部临时参数修改、重置、剪贴板导入、草稿载入/保存/删除与实时预览，仅保留目标切换浏览与现有导出文本查看复制。排查日志并修复底层文件冲突（备份后移除已核验的 `.corrupt.lock` 或恢复有效 `.bak`）后重启即可退出隔离态。

---

## 开发与扩展

[能力与执行器](#能力执行器一览) · [加载与热重载](#加载入口与热重载) · [权限与校验](#能力查询访问权限与加载校验) · [EOM 原理](#eom受管对象模型与-mixin-治理) · [EOM 接入手册](docs/eom-guide-and-examples.md)

当前原生模组使用 Kotlin 2.2.21 与 Java 17。声明式接口以 `dev.epiphy.api.v7.*` 为准。[PROTO v6](docs/archive/proto_v6_schema.json) 仅供历史查阅，原生模块不提供旧协议转换器。各模块独立维护 `assets/<modid>/lang/{en_us,zh_cn}.json`，由 `BusTextCatalog` 汇总。

## V7 声明式 API

V7 清单描述要调用的能力、参数和触发时机。无论清单来自数据包、KubeJS 脚本还是模组代码，加载器都会先校验声明，再将操作交给对应模块的执行器。

| 规则 | 写法与行为 |
| :--- | :--- |
| **量纲与格式** | 距离 `"30 block"`、`"12 px@64"`，时长 `"20 tick"`、`"1000 ms"`，角速度 `"90 deg/s"`，颜色 `"#E89B24"`。相同量纲可自动换算，量纲不匹配时加载失败。 |
| **依赖声明** | 加载器根据步骤中的能力标识（如 `fx3d.item`）推导依赖，并核对能力主版本，无需重复填写 `requires`。 |
| **可见范围** | 清单内部引用使用 `locals`（`$locals.*`）。对外共享使用 `define`，必须带 `<owner>:` 前缀，禁止跨所有者覆盖。撤销清单时一并撤销其导出项。 |
| **生效时机** | 物品图层、方块声场等静态绑定在加载后生效。弹幕和世界特效在加载时注册模板，由运行期事件触发。 |
| **预设** | 预设为已有能力指定一组参数。例如，三正交面片星芒是 `fx3d.point_instance` 的一种预设。 |

### 加载入口与热重载

**数据包**　将 JSON 清单放入 `data/<namespace>/epiphy_v7/<file>.json`。加载世界或执行 `/reload` 时，系统会自动校验并加载清单。

**KubeJS**　两个底座均可通过 `EpiphyNative.submitV7Program(...)` 提交清单。如果脚本随 `/kubejs reload` 重复执行，使用 `EpiphyNative.upsertV7Program(...)` 更新同一 `programId`，避免重复注册。`core-bus` 还提供 `EpiphyControlBus.upsertV7(...)`。

**Kotlin / Java**　通过 `V7Program.create(...)` 构建清单，再按需调用 `loadBatch`、`upsertBatch` 或 `reloadAll`。

### 能力执行器一览

缺少所需执行器时，清单加载会返回 `EXECUTOR_NOT_REGISTERED`。仅用于定义预设的能力由其他操作引用。

| 能力 | 执行器状态 |
| :--- | :--- |
| `object_model@1` | 已挂接（`epiphy-core`，`epiphy-object-model` 在场时启用） |
| `fx3d.item` · `fx3d.world` | 已挂接（`epiphy-fx3d`） |
| `fx3d.point_instance` | 仅预设能力，经 `define.presets` 声明并由 `fx3d.world` 消费 |
| `surface2d.hud` · `surface2d.block` | 已挂接（`epiphy-surface2d`） |
| `audio.field` | 已挂接（`epiphy-audio`） |
| `world.ops` | 已挂接（`epiphy-worldops`） |

### 示例 1：Kotlin / Java 强类型 API

<details>
<summary>创建、加载、触发与撤销清单</summary>

```kotlin
// 创建归属于 "example_pack" 的 V7 清单；programId 用于单独触发运行期模板或整批撤销
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {

    // 1. 局部材质：仅本清单可见，不写入全局注册表
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))

    // 2. 全局定义：导出为 "example_pack:flare_mat"，define 内禁止引用 $locals.* / $vars.*
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))

    //    具体形态注册为通用能力 fx3d.point_instance 的预设
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",                // quad / cross2 / cross3 / octa
        "mat" to "example_pack:flare_mat"
    ))

    // 3. 公共默认值与仅作用于运行期操作的信封默认值
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(
        tier = "high",                      // low / normal / high / critical / system
        lifeMode = "timed",                 // timed / persistent / manual / channel / once / active / screen_session
        priority = 8,
        cost = 2                            // 单步 <= 24，单清单运行期累计 <= 600
    )

    // 4. 带量纲变量，引用处自动校验维度
    variable("effectRadius", V7Values.blocks(30.0))
    variable("fadeDur", V7Values.ticks(20.0))

    // 5. 执行步骤（统一结构：on / op / target / meta / params）

    // [静态] 加载时立即为物品绑定 3D 图层
    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf("mat" to "\$locals.materials.ribbon_glow")
    )

    // [静态] 为方块绑定周期 2D 平面广播
    step(
        on = V7Capability.SURFACE2D_BLOCK.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf(
            "radius" to "\$vars.effectRadius",
            "interval" to "\$vars.fadeDur",
            "title" to "区域能量波动"
        )
    )

    // [运行期] 加载时只登记模板，不会立即弹出
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),
        params = mapOf(
            "duration" to "3000 ms",
            "text" to "系统已就绪"             // 显式归属 STRING 维度，避免被误解析为颜色
        )
    )
}

val report = runtime.loadBatch(listOf(manifest))                               // 两阶段加载，异常自动回滚
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "player_interact")) // 事件发生时触发运行期模板
runtime.revokeProgram("demo_prog")                                             // 整批撤销
```

</details>

### 示例 2：KubeJS 脚本

<details>
<summary>查询能力与校验清单</summary>

```js
// 1. 查询能力可用状态（模块与执行器维度）
//    AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH / NOT_BOOTSTRAPPED
var status = EpiphyNative.checkCapability('fx3d.item', 1)

// 2. 可选探测底层门面（直取许可维度：core-lite / -Depiphy.devMode=true 下可用；core-bus 默认返回 null，请走第 3 步 V7）
var item3d = EpiphyNative.getItem3D()
if (item3d == null) {
  // core-bus 受控模式下应走 V7 清单或 EpiphyControlBus.submitV7(...)，勿直接调用 requireItem3D()
}

// 3. 幂等提交或静态契约预演（upsertV7Program 适合 /kubejs reload；validateV7Program 仅校验格式、量纲与引用）
var checkRes = EpiphyNative.validateV7Program({
  format: 7,
  owner: 'example_pack',
  defaults: {
    common: { namespace: 'example_pack', group: 'demo_group' },
    vars: { effectRadius: '30 block', fadeInTime: '20 tick' }
  },
  run: [
    {
      on: 'audio.field',
      op: 'bind',
      target: 'example_pack:demo_block',
      params: { range: '$vars.effectRadius', fadeIn: '$vars.fadeInTime' }
    }
  ]
})
if (!checkRes.valid) {
  console.warn('[Epiphy V7] 清单校验失败: ' + checkRes.errors.join('; '))
}
```

</details>

### 能力查询、访问权限与加载校验

- **能力查询**　`checkCapability(...) == 'AVAILABLE'` 仅表示模块与执行器已就绪。直接访问引擎前，使用 `EpiphyNative.isDirectEngineAccessAllowed()` 检查权限。
- **直接访问**　在 `core-bus` 和聚合包中，`EpiphyNative.get*` 默认返回 `null`，`require*` 抛出 `SecurityException`。常规调用请通过[清单入口](#加载入口与热重载)提交。`-Depiphy.devMode=true` 仅用于本地排错。
- **加载校验**　`validateV7Program(...)` 检查清单语法与量纲。实际调用 `loadV7Programs(...)` 或 `upsertV7Programs(...)` 时，还会检查执行器注册状态和适用的总线权限。

---

## EOM：受管对象模型与 Mixin 治理

**Epiphy Object Model（EOM，昙，Epiphyllum oxypetalum）** 是 Epiphy 用于管理 Mixin 注入点和组合模块声明的对象模型。模块通过 Mixin 或 MixinExtras 声明注入方法，EOM 为每个受管节点记录归属、冲突规则和故障策略。

[冲突处理](#它解决什么问题) · [运行机制](#能做什么) · [最小接入示例](#最小示例受管-mixin) · [使用手册与完整示例](docs/eom-guide-and-examples.md)

### 它解决什么问题

| 场景 | EOM 的处理方式 |
| :--- | :--- |
| 多个模块声明同一注入点 | **准入仲裁**根据主权、侵入度和权重选择节点。`before` / `after` 约束 `object_model@1` 的分派顺序。Java 注入方法的实际执行顺序仍由 Mixin 决定。 |
| 注入方法连续抛出异常 | **方法级熔断**按节点计数，达到阈值后停用相应方法。配对钩子可通过 `faultGroup` 一起停用。 |
| 运行期间需要停用补丁 | **运行期撤销**可按节点或模块停用行为。下次进入方法时跳过相应节点，已织入的字节码保留。 |
| 排查注入点未生效的原因 | **决策树**列出每个注入点的准入结果和排除原因，可通过 `/epiphy debug` 或 `getEomDecisionTrees()` 查看。 |
| 下游模块复用或调整上游配置 | **加载期求值**在加载或重载时处理预设重定向、注入点重定义、跨模块字段继承和对象关系改写。 |

### 能做什么

- **拼入与改写**：默认 `COMPOSABLE` 作用域，允许下游模块在上游注入点叠加行为；上游可用 `sealedSlots` 封存关键槽位，或显式声明 `ISOLATED` 排他。
- **拦截与替换**：完整支持 `@Inject`、`@WrapMethod`、`@WrapOperation`、`@WrapWithCondition`、`@Modify*`；节点被撤销或熔断时自动回退到原版行为（例如 `@WrapOperation` 直通原调用，`@WrapWithCondition` 返回 `true`）。
- **故障策略可选**：普通钩子默认吞掉异常并回退；涉及矩阵栈或取消逻辑的钩子可用 `RECORD_AND_RETHROW`，计数熔断的同时把异常继续抛出，避免状态失衡被掩盖。
- **重定向上游预设**：声明 `domain:旧预设->新预设` 后，`PresetRegistry` 解析时自动跳转，撤销后恢复。
- **冷路径多继承与关系改写**：对象可声明多个父对象并合并字段（支持跨注入点查找）；也可增删、替换父对象或添加有类型的连接边。
- **非线性拓扑调用**：在 V7 `object_model@1` 分派路径中，多个分支可归入同一 `mergeGroup`，全部完成后由归约函数汇总结果。

### 最小示例：受管 Mixin

<details>
<summary>Java 示例 · 声明受管注入点</summary>

```java
@V7Envelope(owner = "example_mod", programId = "item_overlay", side = EomMixinSide.CLIENT)
public final class ItemOverlayV7 {
    private ItemOverlayV7() {}

    @Mixin(ItemRenderer.class)
    public static abstract class RenderHooks {

        @EomNode(
            id = "tail_layer",
            targetPoint = "minecraft.item_renderer.tail_overlay",
            intrusiveness = EomIntrusiveness.APPEND
        )
        @Inject(method = "render(...)V", at = @At("TAIL"))
        private void appendOverlay(/* 与官方 Mixin 写法一致的参数 */ CallbackInfo ci) {
            ItemOverlayHooks.renderTailLayer(/* ... */);   // 共享状态放在 mixin 包之外的类中
        }
    }
}
```

</details>

三层结构对应三种职责：`@V7Envelope` 声明归属与默认策略，内部 `static @Mixin` 指定目标类，`@EomNode` 声明每个注入方法自己的槽位、拓扑与故障策略。`.mixins.json` 只需保留空的类列表，内部 Mixin 由插件自动发现。完整规则、各注解回退行为与已知边界见 **[EOM 使用指南与受管 Mixin 示范手册](docs/eom-guide-and-examples.md)**。

> [!NOTE]
> 已知边界：Java Mixin 注入点之间的物理执行先后仍由 Mixin 自身决定，`before` / `after` 在此路径上用于依赖检查、决策树导出与 `EomFastGate` 顺序查询（`getUnitOrderRank` / `resolveActiveInjectionRedirect` / 线程局部共享态）；严格按拓扑执行与 `mergeGroup` 归约发生在 `object_model@1` 分派路径。Mixin 类被物理织入与阶段 A 槽位激活属于两个独立维度，落选节点在方法首部由整数槽即时旁路。多继承与关系改写只在加载期求值，不在运行期修改 JVM 类继承结构。

---

## 架构一览

下图以受控底座为例。实线表示运行期请求，虚线表示模块协作或编译期依赖。精简底座不包含图中的控制总线。

```mermaid
flowchart TB
    EXT["外部调用方<br/>KubeJS 脚本 · DataPack · 管理员指令"]
    BUS["控制总线 epiphy-bus<br/>权限阀 · V7 校验与配额 · EOM 编排 · 审计"]
    FEAT["功能模块（彼此零横向耦合）<br/>epiphy-surface2d · epiphy-fx3d · epiphy-audio · epiphy-worldops"]
    CORE["核心 epiphy-core<br/>存储 · 日志 · 诊断 · 着色器池 · 全服唯一方块追踪"]
    EOM["对象模型库 epiphy-object-model（纯 Java 17 零前置）<br/>EOM 声明模型 · 仲裁与拓扑编译 · 受管 Mixin 织入"]
    API["薄契约 epiphy-api（零游戏依赖）<br/>V7 IR · ControlBusSpi · BusTextCatalog · 通用原语"]

    EXT -- "提交清单 / 指令" --> BUS
    BUS -- "审批后下放" --> FEAT
    BUS -. "受控读写" .-> CORE
    FEAT -. "特权窗口 / 共享方块追踪" .-> CORE
    FEAT -. "状态上报 bus.signal" .-> BUS
    FEAT -. "编译期单向依赖" .-> API
    FEAT -. "编译期 AP 与受管 Mixin（按需）" .-> EOM
    BUS & CORE -. "编译期单向依赖" .-> API
```

各功能模块在编译期互不依赖，也不依赖 `epiphy-bus`。`epiphy-object-model` 可独立构建。模块职责、连接方式和故障隔离机制见[控制总线架构规范](docs/control-bus-architecture-proposal.md)。

<details>
<summary><b>仓库目录结构</b></summary>

```text
.
├── epiphy-api/            # 薄契约层：V7 基座与量纲、V7CanonicalExporter、通用 GUI 纯基座 SPI (panel.*)、ControlBusSpi 与 BusTextCatalog、DirectCoreWindow、EomGovernanceBridge
├── epiphy-object-model/   # 独立纯 Java 17 零前置 EOM 库：EOM 声明模型、五档准入仲裁、Kahn DAG 拓扑、跨环境检视快照 (inspect.*)、@V7Envelope 注解处理器与字节码织入器
├── epiphy-core/           # 核心基础设施（modId: epiphy）；与对象模型编译核合并即为 core-lite 底座
│   ├── src/main/          #   原子存储、数据管理、异步日志、配置中心、CoreEomPanelContributors、遥测、着色器、全服唯一 NativeBlockTrackerService、内核认领与握手隔离
│   └── src/compat/        #   KubeJS 调用网关 EpiphyNative 与 EpiphyMath（含 ScriptDataNormalizer）
├── epiphy-bus/            # 控制总线；打包期与 core + object-model 合并为 core-bus 底座
│   ├── src/main/          #   GovernedControlBus、权限阀（放行/拒绝裁决 + 撤销墓碑 + 按名授权确认令牌）、IMixinConfig 外部 Mixin 反向审计与 BusMixinPanelContributor
│   └── src/compat/        #   KubeJS 调用网关 EpiphyControlBus
├── epiphy-surface2d/      # 2D 功能模块（modId: epiphy_surface2d）：文字合批、FBO 合成、受管界面 Mixin、纯基座控制面板 (EpiphyControlPanelScreen / SmoothVectorRenderer / ScissorStack) 与世界平面交互
├── epiphy-fx3d/           # 3D 功能模块（modId: epiphy_fx3d）：物品 3D 引擎、fx3d.item / fx3d.world 执行器、程序化网格、世界批量图元
├── epiphy-audio/          # 空间音频模块（modId: epiphy_audio）：服务端声场调度与球簇合并、客户端 3D OpenAL 访问器与音乐避让、audio.field@1 执行器与 /epiphy audio
├── epiphy-worldops/       # 纯服务端空间改造模块（modId: epiphy_worldops，零 Mixin / 零客户端类 / 零反射）：分帧流体剥离、加权替换、贴地轮廓、开坑、.nbt 分帧结构放置、写前撤销回滚、world.ops@1 执行器与 /epiphy worldops
├── epiphy-bundle/         # 聚合构建：产出 bundle（含 core-bus + surface2d + fx3d + audio + worldops）、core-bus、core-lite 与独立 object-model Jar
├── kubejs/                # 留存 KubeJS 脚本（基础 bug 修复、创造模式栏、纯数据配方与下游示例）
└── docs/                  # 架构规范、EOM 手册、下一阶段演进总纲、2D GUI 接管演进规划（尚未实施全局原版屏接管）与历史归档 (archive/)
```

</details>

<details>
<summary><b>核心子系统机制与已知边界</b></summary>

1. **存储、配置、资产下放、方块追踪、日志与诊断（`epiphy-core`）**
   - **`AtomicJsonStore<T>`**：先写入同目录 `.tmp` 并 `FileChannel.force(true)` 刷盘后再替换；区分“文件未创建”与“文件损坏”；正本损坏时尝试从 `.bak` 恢复，正本与备份均损坏则重命名为 `.corrupt.<ts>.bak` 并落盘持久隔离锁标记（`.corrupt.lock`）且置拒写标志，防止重启后默认状态覆盖现场或清空撤销墓碑。仅针对单进程写盘，不提供跨进程文件锁。
   - **目录划分（`epiphy-data/` vs `config/`）**：
     - `<gameDir>/epiphy-data/` 存放运行态与世界隔离数据：`worlds/<worldSlug>/`（`permissions.json`、`revocations.json`、`auth_mode.json`、`meta.json`、`logs/`）、`worlds_index.json`、`shared-assets/`（服务端内容寻址资产白名单源目录）与 `client-asset-cache/`（客户端 256 MB LRU 缓存）；
     - `<gameDir>/config/` 存放 6 份独立 `ForgeConfigSpec` 配置文件：`epiphy-common.toml`、`epiphy-client.toml`、`epiphy_surface2d-client.toml`、`epiphy_fx3d-client.toml`、`epiphy_audio-client.toml`、`epiphy_worldops-common.toml`。
     - `EpiphyDataManager` 校验路径边界与盘符，拦截写入 `saves/<world>/` 的安全配置路径；比对存档内 `epiphy_world_id.json` 与外部记录，检测到复制存档时自动分叉独立目录。
   - **`EpiphyAssetDistributionService`**：按 `SHA-256` 报价校验与单报价下载配额（含全服每 Tick 分片上限与符号链接 `toRealPath` 边界检查）下放 `shared-assets/` 下的资产，客户端在独立后台 I/O 线程验签落盘并按 256 MB LRU 淘汰旧缓存。
   - **配置界面**　`EpiphyPanelHostBridge.createBestConfigScreen` 在安装 `epiphy-surface2d` 时打开 `EpiphyControlPanelScreen`，否则使用 `EpiphyConfigScreen`。
   - **`NativeBlockTrackerService`**：全服唯一的物理方块追踪与渐进式区块段扫描底座，统一承接 `LevelChunkBlockChangeMixin` 实时变更与 `NativeBlockTrackerSavedData` 持久化，供 `epiphy-surface2d`、`epiphy-audio` 与脚本共享消费，避免多模块重复扫描。
   - **`EpiphyLogEngine`、`EpiphyDebugHub` 与 `EpiphyRenderPerfReporter`**：有界队列 + 独立守护线程写盘，目录切换命令保序执行，按时间窗口折叠重复日志；诊断中心对单个提供者异常隔离；性能报告在后台守护线程异步落盘（含冷却保护），附带运行环境五元组与 512 帧 P50/P95/Max CPU 提交段统计。
   - **V7 运行时**：`V7ProgramRuntime` 在锁内做影子预演与单批次精准回滚（带 `$locals` 总展开节点预算防指数爆炸），支持 `loadBatch` / `upsertBatch` / `reloadAll` 与原版数据包 `data/<ns>/epiphy_v7/*.json` 自动加载；能力 ID 全链路统一 `Locale.ROOT` 小写规范化。
2. **2D 平面合成与富文本（`epiphy-surface2d`）**
   - **`NativeTextBatchEngine`**：单帧内对相同文本与 SDF 偏好做字形捕获去重（跨帧刷新以跟随图集重排），在各深度阶段内按 `RenderType` 分桶提交，支持 4 档描边精度、可选 ModernUI SDF 与逐字 `shatter` 碎散淡出；关闭批处理器时自动回退至原版 `Font` 绘制。
   - **`FboCachePool` 与 `SurfaceFboCompositor`**：按物理 `guiScale` 分辨率与 32px 步进分桶管理离屏缓冲，绘制静态子树结束前刷出批缓冲并使用预乘 Alpha 缓解半透明边缘发暗，在 `finally` 中重新绑定主 `RenderTarget` 与混合态。2D HUD/Screen 阶段安全；3D 世界平面与光影共存时的策略见 [归档迁移计划书](docs/archive/native-mod-migration-plan.md) §5.4。
   - **界面分层与贴图替换**：容器背景/前景与普通 `Screen` 夹心用 Forge 原生事件；单槽位叠加与受 `enableGuiTextureRemap` 门控的 `innerBlit` 贴图替换使用受管 Mixin，按当前活跃 `Screen` 实例隔离并在过期时清理。
3. **3D 物品与空间特效（`epiphy-fx3d`）**
   - **`NativeItem3DEngine` 与 `NativeItem3DBridge`**：支持 V7 `define.materials` / `define.shaders`、原版 `ShaderInstance`、`NEW_ENTITY` 顶点格式与 4 槽可重入局部缓冲，支持嵌套 BEWLR 且在多 Pass 自定义 Uniform 与多 `RenderType` 间自动分批刷出；`RenderType` 缓存受 LRU 上限 256 约束。
   - **`NativeWorld3DBatchRenderer`**：单位圆周与球壳预烘焙模板、64 槽线性插值螺旋发射器；顶点格式统一对齐 `DefaultVertexFormat.NEW_ENTITY`，兼顾原版与 Oculus / Monocle 等光影扩展管线。
4. **双端空间音频与声场调度（`epiphy-audio`）**
   - 服务端 `AudioServerScheduler` 负责空间声场句柄状态机、玩家层单向淘汰配额保护、实体/方块锚点追踪（订阅 `NativeBlockTrackerService`）与球簇合并（按簇空间半径扩展传播范围），经二进制帧下发；客户端 `AudioClientPlayerEngine`、`ExternalAudioDecoder` 与 `NativeAudioClientAccess` 支持流式 OGG/WAV/MP3/FLAC 解码（多声道自动混音）、监听 `SoundEngineLoadEvent` 安全清理失效 OpenAL 句柄、支持外置音频淡出与原版背景音乐避让。
5. **纯服务端分帧空间批处理与结构放置（`epiphy-worldops`）**
   - `WorldOpsScheduler` 与纯 Java 17 内核 `NativeWorldOpsKernels` 采用 `体积 × 过滤 × 动作` 正交分帧流水线，受 `tickBudgetMs`、`maxColsPerTick`、`maxActiveJobs` 与 `maxRadius` 硬上限约束；通过 `StructureTemplate.save(CompoundTag)` 零反射拆解原版/数据包 `.nbt` 模板实现分帧结构放置，可选记录紧凑 `WorldOpsUndoJournal` 支持按 `jobId` 分帧回滚；作业完成经总线 `world_ops.job_done` 纯数据通道广播，不接收脚本闭包。

</details>

---

## 构建与自动化门禁

在仓库根目录使用 **JDK 17** 构建。Gradle 可从 `~/.jdks` 自动检测 JDK。

```bash
./gradlew check build
```

`check` 覆盖 8 个独立模块的单元测试与全部 9 个子项目（含聚合包 `epiphy-bundle`）的产物门禁检查。

| 门禁 | 主要检查内容 |
| :--- | :--- |
| `epiphy-api:test` | V7 基座契约（量纲、两阶段加载与回滚、执行器缺失拦截、配额）、官方双别名归一化、`BusTextCatalog` 多语言拼合、`BinaryWire`、`SphereClusterMerger` 与 `WorldOpsGeometry` 原语、`object_model@1` / `world.ops@1` 能力矩阵 |
| `epiphy-object-model:test` | 纯 Java 17 零前置核：五档主权与防抢注仲裁、Kahn DAG 与 `mergeGroup` 归约、跨注入点多继承与关系改写、`@V7Envelope` 注解处理器校验、方法级开关与故障策略字节码织入 |
| `epiphy-core:test` | 5 域工程宪章守卫（案例隔离、禁用措辞、反脚本化、Java Mixin 生态、Bus 仲裁边界与组件自洽、反碎片化、组件独立语言包对称与零硬编码中文、GUI 纯基座与真钩子集成）、`.class` 公开 ABI 基线守卫（`PublicApiBytecodeContractTest`）、ASM 致命 `Error` 与 C2S 字节码调用图/反射白名单守卫、全服方块追踪回归、存储故障注入、握手隔离与 Dedicated Server 字节码隔离 |
| `epiphy-bus:test` | 权限阀、撤销墓碑、单次认领、外部 Mixin 反向审计、引擎唯一绑定 |
| `epiphy-surface2d:test` · `epiphy-fx3d:test` · `epiphy-audio:test` · `epiphy-worldops:test` | 纯原生模块回归、二进制编解码、Dedicated Server / 零客户端类 / 零反射字节码隔离、`surface2d.*` / `fx3d.*` / `audio.field` / `world.ops` 执行器闭环 |
| 产物门禁 | 未打入 Kotlin 标准库、AP 服务文件未泄漏进运行期 Jar、JPMS 零拆分包、同级模块零横向耦合、Mixin `refmap` 完整、全量内部 ABI 字节码链接守卫、UTF-8 编码、聚合包与独立 `object-model` 清单有效 |
| 修改留档与提交门禁 (`.githooks/pre-commit`) | 经 `./gradlew installGitHooks` 挂载本地钩子调用 `tools/EpiphyCommitGate.java`（不静默覆盖既有自定义钩子）：支持修改工作树后零索引污染写入固定格式与双段身份留档（`record --worktree` / `verify --worktree`），并在 `git commit` 前强制拦截双语 `README` 契约失步、公开表面变更漏写文档、Markdown 断链/未闭合围栏/占位词及缺失或失配的 `.git/epiphy-audit/` 留档 |

参与开发前请先阅读 [AI 协作宪章](AGENTS.md) 与 [工程宪章](.agent/rules/epiphy-engineering-charter.md)。

---

## 贡献与反馈

### 报告问题

请先[检索已有 Issue](https://github.com/TIR-System/Epiphy-Components/issues)。确认问题仍存在后，使用 [Bug 反馈表](https://github.com/TIR-System/Epiphy-Components/issues/new?template=bug_report.yml)提交。

请提供模组文件名、加载器版本、安装方式、最小复现步骤、预期结果与实际结果。附上完整日志与控制台受管快照。多人环境请同时提供客户端和服务端日志，上传前请隐去凭证及个人信息。

### 提交改动

文档勘误、翻译和局部修复可直接提交 Pull Request。新增模块、公开协议调整和大范围重构，请先查阅[演进规划](docs/next-stage-evolution-roadmap.md)与 [GUI 规划](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md)，通过[功能提案](https://github.com/TIR-System/Epiphy-Components/issues/new?template=feature_proposal.yml)说明使用场景、预期行为及兼容性影响。

[贡献与发布指南](CONTRIBUTING.md) · [PR 检查表](.github/PULL_REQUEST_TEMPLATE.md) · [协作交接说明](README-LLM.md)

---

## 作者与许可证

- **Epiphy-iLLUMs**：项目发起人、玩法设计、核心维护者；负责核心功能设计与实现、工程结构制定、模块化构思、纠错与重构方向。
- **美术贡献者（Art Contributors）**：*单列署名栏，向本项目贡献美术资源的作者均独立署名于此（贡献授权见 [`CONTRIBUTING.md`](CONTRIBUTING.md) §6.2）。*
- **Gemini 4 系列**（使用 Antigravity Agent）在框架设计确定后，主要负责各组件的首轮快速实现。随后参与 WorldOps 调度、音频准入、EOM 预绑定及提交门禁的修订，见[12 月 14 日复核](docs/audit-2026-12-14.md)。
- **Claude 5.5 系列**参与部分代码审计与界面设计，并为后续演进提供建议。
- **ChatGPT 6.3 系列**（使用 Codex）参与用户审计、工程流程设计、Studio 草稿版本管理与渲染时钟审查，见[12 月 15 日复核](docs/audit-2026-12-15.md)。
- **DeepSeek**：吉祥物（Mascot）。

```text
Licensed under RAL v1.6.
Additional Terms: RAL-ECO-MC v1.0 (see LICENSE-ECO-MC.md)
```
*(单行短标识：`RAL-1.6 WITH RAL-ECO-MC-1.0`)*

本项目**源代码与技术文档**适用 **RAL 1.6（Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6，r7）**，并由原始权利人**明示启用独立 Minecraft 生态附加条款 [`RAL-ECO-MC v1.0`](LICENSE-ECO-MC.md)**；**美术文件（贴图、模型、图标、音效等）不纳入开源授权，由原作者保留所有权利**（修改/分叉版本可在分叉与竞争性开发范围内继续使用原美术文件，未经授权严禁用于此外场合）。正式条款一律以 [`LICENSE.md`](LICENSE.md) 与 [`LICENSE-ECO-MC.md`](LICENSE-ECO-MC.md) 中文正式文本为准。

> [!NOTE]
> **项目盈利立场与捐赠归属**：本项目不以盈利作为第一目的，原作者与项目组同样受 RAL-1.6 不得以本项目作为主体直接盈利或独立转售的约束。捐赠给个人归个人所有；捐赠给项目组全部用于项目推进。

> [!TIP]
> **下游 KubeJS `.js` 脚本无需声明许可证**：KubeJS 脚本在整合包分发时本就以明文下载到玩家电脑，因此基于 KubeJS 与 Epiphy 组件编写的下游 `.js` 脚本无需声明许可证。

### 许可证速览：整合包使用者、服主与 Mod 制作者指引

> **效力说明：** 以下速览仅为方便整合包作者、服主、玩家与其他 Mod 制作者快速把握重点，不构成独立法律条款；如与正式文本存在理解分歧，一律以 [`LICENSE.md`](LICENSE.md) 中文正文为准。

#### 给整合包使用者、玩家与服主

| 常见场景 | 是否允许 | 须注意的重点 |
| :--- | :--- | :--- |
| **将本 Mod 放入整合包或搬运分发** | **允许**（受限） | 原样收录合规发行包，保留原作者署名与本许可证；禁止单独收费转售（第 6.2 条）；**除 GitHub 外，严禁在玩家下载或查看文件时要求或变相要求付费、注册或登录账号**（第 13.2 条）。 |
| **在视频平台展示或演示本 Mod** | **允许**（须附链） | **应当直接附上原项目链接**；严禁要求观众点赞、关注、私域引流或类似行为后才告知出处或下载链接（第 13.2 条）。 |
| **编写数据包、配置文件或整合包脚本** | **允许** | 正常的配置、配方与数据包调整属于使用作品；若编写离开本 Mod 即无法运行的独立程序或扩展组件，则按下方「技术性依赖」处理。 |
| **制作并分发界面预设 / 视听预设等生态产出物** | **允许**（受 `RAL-ECO-MC` 约束，严禁直接收费与拆包付费） | 本项目已启用独立生态附加条款 **[`RAL-ECO-MC v1.0`](LICENSE-ECO-MC.md)**（基于向下传染与许可条件及主协议第 6.6 条实质重于形式原则）：非美术部分适用 RAL 开源且严禁直接盈利（含关联分拆及积分/虚拟货币/会员权益变相付费）；**严禁「预设免费、配套贴图付费」等解耦拆包收费**、严禁公开有偿定制或「捐赠后获取」（与 Epiphy 无实质依赖的独立作品不受约束）；允许付费使用教程（不得以附赠完整预设替代售卖）；私人定制仅限一次性非公开有偿委托，须满足不招揽宣传（非商业成果展示除外）/不加密/不改代码/禁一稿多卖（允许单次合购）/原则上仅个人使用（公开或主观批量复制即视同公开适用 RAL 开源）/受让原创美术依法可转让著作财产权；若未获授权沿用其他商业游戏、项目、字体或音乐的受保护具体表达（正常美术风格借鉴及原开发方公开 EULA 明确允许二创/Mod 盈利的情形除外），禁止任何付费定制并须署名「同人二创项目」。 |
| **提取本 Mod 的贴图、模型、图标、音效复用或二创** | **禁止**（除非另获书面授权） | **开源仅限源代码，美术文件由原作者保留所有权利（第 3.2 条）**；可原样随包游玩，不可拆包提取、修改或挪作他用。 |
| **私人服或公益服安装游玩** | **允许** | 正常使用无须公开服务器内部私有配置（第 5.6 条）。 |
| **商业服务器使用本 Mod** | **允许** | **允许商业服务器使用**；但具体是否合规取决于服务器的收费形式，可能违反 Mojang 的 EULA，项目作者不对此作任何建议。*（若将本作品本身包装为独立托管/云服务售卖，仍受 RAL 第 6.2、6.3 条约束；第 6.3 条全栈开源明确豁免密钥、客户数据及敏感安全配置，同时禁止借商业机密隐藏复现必需功能逻辑，并区分通用第三方基础设施与不可替代闭源核心。）* |

> [!NOTE]
> **开服推荐（非强制）：** 如果你计划开服使用本项目，**推荐把项目原作者拉进服务器群组里**——这不是强制标准，只是原作者本人比较喜欢看。

#### 给其他 Mod 制作者

| 与本项目的关系 | 判定标准 | 是否需要授权 | 是否会被 RAL 传染 | 关键要求 |
| :--- | :--- | :--- | :--- | :--- |
| **修改或分叉（Fork）本项目** | 修改、派生本项目源代码 | 无需额外授权 | **是（向下传染）** | 衍生源代码须按 RAL 开源并保留第一署名与原作者署名；**可在分叉与竞争性开发范围内继续使用原美术文件，但未经授权严禁用于此外任何场合**（第 3.2 条、第四条）。 |
| **硬依赖或附属 Mod（技术性依赖）** | **不使用本项目提供的功能就无法独立运行**（无论静态还是动态链接，严禁套壳规避） | 无需额外授权 | **是（向下传染）** | 你的 Mod 源代码整体须按 RAL 开源（第 5.2 条）；且不自动获得原美术文件授权。 |
| **平行联动（软兼容）— 源码可见且自由的 Mod** | **不安装本项目也能独立运行**，仅在检测到本项目时提供可选联动；你的 Mod 源码对公众可见且自由 | **无需授权** | **否（不传染）** | 不复制本项目源码、不盗用美术文件、不冒充官方即可（第 5.3 条第 1 项）。 |
| **平行联动（软兼容）— 闭源或非自由的 Mod** | **不安装本项目也能独立运行**，但你的 Mod 闭源、专有或限制修改、分叉自由 | **必须先获原作者书面授权** | **否（不传染）** | 获书面授权后可在非依赖边界内联动；一旦演变为硬依赖，则转为触发传染（第 5.3 条第 2、3 项）。 |
| **仅数据交换或独立实现** | 仅通过标准数据格式通信，或完全独立从零实现同类功能 | 无需授权 | **否（不传染）** | 不构成实质性引用或技术性依赖（第 2.7 条、第 5.2 条）。 |

#### 核心要点速记

1. **只向下传染：** 传染性仅约束修改、衍生及「不使用本项目功能就无法独立运行」的硬依赖下游；既不反向影响上游，也不横向影响平行联动。
2. **平行联动看自由：** 源代码可见且自由的程序可直接平行联动；闭源或非自由程序平行联动须事先取得原作者书面授权；二者只要保持独立可运行，均不被传染。
3. **只开源代码，美术保留所有权利：** 贴图、模型、图标、音效等美术文件不随代码开源；修改与分叉版本可在「分叉与竞争性开发」范围内继续使用原美术文件，但未经授权严禁用于此外任何地方。
4. **允许商业集成，禁止独立转售：** 可将代码集成至具有独立核心价值的商业产品，禁止套壳单独转售本项目；商业服务器允许使用，但须自行承担 Mojang EULA 合规责任。
5. **分发无门槛，演示禁引流：** 除 GitHub 外，下载或查看 RAL 文件的渠道不得要求或变相要求付费、注册或登录账号；视频演示须直接附上项目链接，禁止以点赞、关注、私域引流作为获取前提。
