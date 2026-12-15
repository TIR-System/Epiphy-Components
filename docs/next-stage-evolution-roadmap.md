# Epiphy 下一阶段演进总纲：控制台与独立 Studio 补完、EOM 行为类编译器及遗留收尾推进表

> **文档定位**：承接原生化迁移与基础控制面板阶段收官后的下一阶段工程推进总纲，集中记录三大核心推进事项与历史规划收尾项：
> 1. **控制台主页面升级与独立 `EpiphyStudioScreen` 可视化创作台**（含原 `S3 / S3.5 / S4 / S5` 遗留收尾项整合）；
> 2. **EOM 面向行为类编译器**（Java 17 独立行为前端 · Mixin 能力零方言 + 高级受管 ASM 双路后端 · EOM 完整多继承 · 默认受管与专属 GUI 检视界面）；
> 3. **与 2D 全域 GUI 安全接管规划的协同推进节奏**（详见 [`surface2d-gui-takeover-and-v7-preset-roadmap.md`](surface2d-gui-takeover-and-v7-preset-roadmap.md)）。
>
> **状态**：`ACTIVE_ROADMAP`（现行唯一主推进文档与迭代排期权威源；已完成的历史迁移与阶段规划已统一归档至 `docs/archive/`）。  
> **关联现行规范**：[`.agent/rules/epiphy-engineering-charter.md`](../.agent/rules/epiphy-engineering-charter.md) · [`docs/control-bus-architecture-proposal.md`](control-bus-architecture-proposal.md) · [`docs/eom-guide-and-examples.md`](eom-guide-and-examples.md) · [`docs/surface2d-gui-takeover-and-v7-preset-roadmap.md`](surface2d-gui-takeover-and-v7-preset-roadmap.md) · [`docs/migration-ledger.md`](migration-ledger.md)  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

### 文档权威链（Document Authority Hierarchy）

| 文档 | 权威角色 | 管辖范围与冲突裁决规则 |
| :--- | :--- | :--- |
| [`docs/next-stage-evolution-roadmap.md`](next-stage-evolution-roadmap.md) *(本文)* | **唯一执行排期源 (`ACTIVE_ROADMAP`)** | 决定各轨道（A / B / C）的下一步实施顺序、阶段切分与验收状态；其他文档中的历史排序均服从本文。 |
| [`docs/eom-guide-and-examples.md`](eom-guide-and-examples.md) | **现状能力与边界手册 (`CURRENT_SPEC`)** | 仅描述当前已实现的 EOM 语法、API 与运行期已知边界；原 §7.2 独立排期已收编至本文轨道 B。 |
| [`docs/control-bus-architecture-proposal.md`](control-bus-architecture-proposal.md) | **架构裁决基准 (`ARCH_BASELINE`)** | 约束五层受控架构不变量、安全红线与分层职责；不决定当前迭代排期。 |
| [`docs/eom-behavior-forking.md`](eom-behavior-forking.md) | **前瞻设计提案 (`PROPOSAL · UNIMPLEMENTED`)** | 讨论按需运行期行为分叉与热编辑的候选方案与实验方法；不改变本文既有里程碑状态。 |

> **阶段收官规则（自动化验收 vs 实机核验）**：下表将「自动化验收」与「实机核验」拆为两列。涉及渲染、GUI、音频、热重载或多人同步的阶段，仅通过无头单测与 `check build` 时最高记为 `CODE_VERIFIED`，须补齐带五元组环境摘要（MC / Forge / GPU / 光影 / 整合包规模）的实机核验方可视为完全收官；纯 JVM / 编译器核心 / 门禁阶段实机项记为 `N/A (pure-JVM)`。

---

### 轨道 B 与 GUI 接管的下一轮实验（计划）

按[产品边界](engineering-lifecycle-proposal.md#产品边界与开发过程)审查[行为分叉提案](eom-behavior-forking.md)。游戏内替换绘制属于界面创作。Surface2D 负责选择与预览，EOM 验证执行版本的切换和撤销。通用 JVM 编辑器超出本项目职责，独立评估。先不扩大公共 API。

1. 用一个此前未知的界面验证能否从公共入口取得可信实现、操作原实例并切换。没有可控入口时保留原路径并报告限制。不能以遮盖旧绘制证明接管。
2. 比较未启用、替换和撤销三种状态。记录原绘制与新绘制调用次数，核对输入、提示和其他区域。替换后旧绘制仍执行或撤销后重复执行都应判失败。
3. 反复编辑、切换界面、注入编译失败再卸载。测启动与帧开销、保留版本数和恢复结果。若失效版本持续累积，暂停扩大覆盖面。保留复验样本和结论后再决定是否继续。

## 1. 整体三条演进轨道与衔接关系

```mermaid
flowchart LR
    A["轨道 A · 控制台主页面 & 独立 Studio<br/>概览实用监控 · 独立 EpiphyStudioScreen · 全模块可视化编辑器<br/>（同步清零原 S3 / S3.5-C / S4 / S5 收尾项）"]
    B["轨道 B · EOM 面向行为类编译器<br/>Java 17 独立行为前端（Mixin 零方言 · 默认受管）<br/>支配图仲裁 & 确定性多继承（Traits/DAG） · Mixin + 受管 ASM 双路后端 · 专属 GUI 检视"]
    C["轨道 C · Surface2D 全域 GUI 安全接管<br/>非破坏式控件采集 · 性能敏感真短路 · V7 预设快捷流通<br/>（详见 surface2d-gui-takeover-and-v7-preset-roadmap.md）"]

    A -- "复用拾色器 / 2D 拖拽画布 / 双向导入导出基建" --> C
    B -- "以高层行为语法 + 多继承 Trait 编写安全接管逻辑" --> C
```

---

## 2. 轨道 A：控制台主页面升级、独立 Studio 窗口与遗留收尾

### 2.1 明确边界与架构修正

1. **现有子界面工作区保持不变**：`组件设置`、`注入拓扑`、`调试遥测` 三个现有子页的视觉风格、底纹与布局骨架维持现状不做无谓返工；仅将此前塞在 `调试遥测` 底部的静态文本 Studio 表单移出，使 `调试遥测` 回归纯粹的帧耗时、日志、健康自检与熔断复位。
2. **Studio 不进入顶栏第 5 分区，而是独立配置窗口**：控制台顶栏维持现有 4 项（`概览` / `组件设置` / `注入拓扑` / `调试遥测`）；创作与可视化编排全部迁入独立的 **`EpiphyStudioScreen`** 窗口，通过主页面（或配置界面内入口、`/epiphy surface2d studio`）打开，关闭后可无缝返回原配置界面或游戏。
3. **主页面聚焦控制中心仪表风格**：仅在主页面（`概览`）深化「控制中心 / 测绘圆盘 / 等高线」的视觉语言，并补齐面向玩家与服主的实用实时状态监控，不再仅陈列模组内部计数。

### 2.2 主页面（概览控制中心）实用信息补齐

以低频快照（2–4 Hz 采样，避免渲染帧重复构造字符串与对象）呈现三类高频实用信息：
- **实时性能监控卡**：实时 FPS 与近期帧时间折线（P50 / P95 / Max）、JVM 堆内存占用条与 GC 速率、视距内已加载区块数与实体数、单人内置服 MSPT/TPS（联机显示实时网络 Ping 延迟）。
- **账号与会话状态卡**：玩家头像、用户名、**账号认证类型只读识别**（`正版 Microsoft / MSA`、`离线 Offline`、`第三方外置认证如 Authlib-Injector / 自定义 Yggdrasil`——仅读取客户端本地会话类型与启动器环境变量特征，绝不触碰、不存储、不展示任何 Token）、当前模式（单人本地 / 多人联机）、所在维度与坐标；提供一键**「录屏隐私遮罩」开关**用于隐藏账号名、UUID 与服务器地址。
- **运行环境快览与 Studio 直达入口**：Minecraft / Forge / KFF 版本、GPU 与 OpenGL 摘要、光影（Oculus / Iris）启用状态、`guiScale`，以及醒目的「打开独立 Studio 创作台」按钮。

### 2.3 独立 `EpiphyStudioScreen` 与底层契约升级

现有 `StudioParamSpec` 仅含 `Text / Toggle / Choice / Range` 四种纯表单项且缺少运行期预览接口，导致 2D、3D 与音频编辑界面严重退化为手填 ID。升级方案如下：

1. **契约层扩展（`epiphy-api`，保持零 MC/GL 依赖）**：
   - 扩充 `StudioParamSpec`：`Color`（RGB/ARGB 可选）、`BlockRef`、`ItemRef`、`SoundRef`、`Transform2D`（位置/锚点/缩放/倾角）、`PresetRef`（关联已有预设并附通俗用途说明）与 `GroupHeader`（基础/外观/动效/高级折叠分组）；
   - 扩充 `StudioTargetDescriptor`：新增 `previewCapabilities`（`CANVAS_2D_GIZMO` / `WORLD_LIVE_PREVIEW` / `MINI_3D_VIEWPORT` / `AUDIO_AUDITION` / `CURVE_PLOT`）、`triggerPreview(values)` 与 `stopPreview()`，全部预览均运行在客户端本地沙盒命名空间，关闭窗口自动清理；
   - 增加 `importFromText(rawText)` 双向导入解析接口，支持把剪贴板里的 V7 JSON 或扁平命令反向回填到可视化控件中继续微调。
2. **宿主高质量自绘控件（`epiphy-surface2d`，拆分为独立文件，不再堆入 `EpiphyControlPanelScreen.kt`）**：
   - **完整可视化拾色器（`ColorPickerWidget`）**：2D 色相-饱和度/亮度光谱板 + 色相光谱条 + 灰度/亮度调节条 + Alpha 透明度条（棋盘格透底对比）+ 十六进制双向输入框 + 常用色板；
   - **可视化方块 / 物品选择器（`BlockItemPickerModal`）**：真实渲染物品/方块图标网格 + 中英文翻译名与 ID 模糊搜索 + 按 Mod 过滤 + **「拾取准星所指方块」** + **「拾取主手物品」**；
   - **三源可视化音频浏览器（`AudioBrowserModal`）**：
     - **原版与 Mod 音效**：读取 `ForgeRegistries.SOUND_EVENTS` 及原版 `SoundManager` 字幕本地化翻译（补齐唱片/音乐物品名，无字幕按路径分类），支持中英文翻译名、命名空间与 ID 搜索，每行提供 **`▶ 试听` / `■ 停止`**；
     - **本地外部音频（`file:`）**：扫描本地音频目录的 `.wav / .ogg / .mp3 / .flac`，展示格式与时长、支持直接试听与「打开目录 / 新建外部音频别名定义」；
     - **服务端共享音频（`server:`）**：拉取 `EpiphyAssetDistributionService` 服务端共享资产列表（标注文件大小与本地缓存命中态），支持试听与选用；
   - **穿透画布与实时预览区**：支持一键切入半透明「穿透世界模式」，让 2D 弹幕拖拽画布（鼠标拖拽位置、9 点锚点吸附、原版 HUD 禁区框、拖角缩放与旋转手柄）、准星方块悬浮预览、脚下/准星 3D 特效循环预览、点实例 3D 旋转微缩视口、以及 3D 音频衰减曲线实时折线图 + 现场 3D 试播全部“所见即所得”。

### 2.4 历史规划剩余收尾与代码真相核验补齐清单

经 2026-12-07 对照真实源码逐项复核，以下为从已归档文档与 `migration-ledger.md` 中完整抽取的收尾任务与阶段承接清单（其中第 2 项与第 3 项主体已于下方 `Stage C1–C3` 落地并验真，第 1 项与可见性收紧由 `Stage C4` 承接）：

1. **治理 UI 与服务端 C2S 协议收尾（由 `Stage C4` 承接，原 Stage S3 分区 B / C 遗留）**：
   - 玩家分层权限与作用域管理 UI（接入服务端控制面板治理 C2S/S2C 协议，校验真实 `STRICT_OP / ADMIN` 后管理 `grant / revoke` 与 `owner` 封禁，现行指令入口 `/epiphy auth` 继续作为权威基线）；
   - 补齐原 Stage S3 退出门禁中尚未落地的「伪造非 OP 普通玩家向服务端发送权限修改 / `denyOwner` / 全局开关 C2S 报文」无头安全单测（目前面板侧尚无对应治理 C2S 通道）；
   - `PresetRegistry` 在线预设映射下拉切换 UI；
   - `MIG-GUI-004`（`epiphy-bus`）：CoreMod 脚本声明在拓扑视图中的独立呈现与取证方式。
2. **模块接入与底盘缺口补齐（已于 `Stage C1 / C3` 完成主体，光影分级降级由 `Stage C4` 承接）**：
   - **`:epiphy-worldops` 控制台接入**（已完成）：已注册 `PanelDomainStatus`、`PanelSectionContributor` 与 `WorldOpsStudioTarget`，与概览“已挂载模块数”和“已注册接入模块域”对齐；
   - **光影包运行态活跃检测与自动分层降级**：`OverviewRuntimeSampler` / `compat.ShaderPackRuntimeProbe` 已接通 `IrisApi.isShaderPackInUse()` 只读探针与光影状态显示，`world_plane` 自动分层降级保护并入 `Stage C4` 完成；
   - **`Surface2DBlockTracker` 多发射源冲突仲裁补全**（已完成）：已完整区分 `overlap` / `merge` / `nearest` / `latest` / `stagger` 五档行为。
3. **全模块 Studio 能力覆盖与消费者验收（已于 `Stage C2 / C3` 完成核心落地，内部可见性与实机基线由 `Stage C4` 收尾）**：
   - 已将 `surface2d.hud`、`surface2d.block`、`fx3d.world`、`fx3d.point_instance`、`fx3d.item`、`audio.field`、`world.ops` 与 `object_model` 完整接入独立 `EpiphyStudioScreen`；
   - **纯 KubeJS 功能提供版 EOL 边界同步**：纯 KubeJS 脚本格式的功能提供旧版（`legacy-kubejs` 分支）已正式 EOL，因此原 `native-mod-migration-plan.md` M5 未实现的 `kubejs_epiphy_*.json` 旧档单向导入器标记为 **不再规划实现（Won't Do）**；而**通过 KubeJS 调用原生 Mod 接口为长期受支持用法**（欢迎贡献与反馈），Studio 按各自真实消费入口提供 V7 JSON 清单、`define` 预设、`/epiphy` 扁平指令或 KubeJS 调用片段导出（不支持格式返回空串并在 UI 禁用）；
   - 已落地 Studio 磁盘草稿箱（`<gameDir>/epiphy-data/studio-drafts/*.json`，含符号链接真实路径检验与拒绝 `saves/<world>/` 路径）；
   - `epiphy-surface2d` 及控制总线阶段三的底层引擎类可见性收紧与实机五元组性能基线记录（含原 M4 性能实测收尾）并入 `Stage C4` 推进。

#### C. 全模块能力覆盖面与声明式导出

**验收状态** `VERIFIED`

> **状态边界说明**：此处 `VERIFIED` 代表源码能力已接通并通过仓库内无头消费者自动化单测；项目尚未对外公开发版，实机五元组性能基线与治理 C2S 通道仍归属下方 `Stage C4` 待推进。

独立 `EpiphyStudioScreen` 窗口与全模块 8 能力（`surface2d.hud`、`surface2d.block`、`fx3d.world`、`fx3d.point_instance`、`fx3d.item`、`audio.field`、`world.ops`、`object_model`）可视化控件、沙盒预览、按操作严格区分的导出/回填矩阵与磁盘草稿箱已落地并通过对应消费者自动化测试：
- **四格式可用与往返范围**：`surface2d.hud`（`push` 支持 V7 / `define` / 扁平指令 / KubeJS；`patch` / `close` 支持 V7 / 扁平指令 / KubeJS）；`fx3d.world`（`push` 支持 4 格式；`patch` 支持 V7 / KubeJS；`stop` 支持 V7 / 扁平指令 / KubeJS）；`fx3d.point_instance`（仅 `define` 与 KubeJS `upsertV7Program`）；`surface2d.block`、`fx3d.item`、`object_model` 及 `audio.field` 的 `bind` / `unbind`（仅 V7 与 KubeJS `upsertV7Program`，无扁平指令与 `define`）；`audio.field` 的 `play`（固定世界坐标支持 V7 / `/epiphy audio pos` / `EpiphyAudio.at` 含维度与坐标三向往返；相对坐标 `~ ~ ~` 仅支持扁平指令与 KubeJS，静态 V7 显式禁用并提示原因；全局 2D 与 `stop` 支持 V7 / 扁平指令 / KubeJS）；`world.ops`（全部 8 操作支持 V7 / 扁平指令 / `EpiphyWorldOps.*` KubeJS 三向往返，无 `define`）。
- **只读查询与越界拒绝**：`status`、`list`、`presets`、`cancel all`、带偏移相对坐标 `~5` 或未知操作在剪贴板导入时均显式拒绝并保留原表单状态。

**验收条件**

- [x] 模块能力：`surface2d.block`、`surface2d.hud`（含图元节点模板与轨道）、`fx3d.item`、`fx3d.world`、`fx3d.point_instance`、`audio.field`、`world.ops` 与 `object_model` 覆盖公开操作、320/454/宽屏响应式可达性与描述符显隐驱动。
- [x] 音频资产：原版/模组注册音源（含本地化字幕/分类）、本地 `file:` 及别名和服务端 `server:`（OP 门控异步扫描与报价）支持可视化浏览、试听并往返保留；服务端 MP3 场景已验证 `transfer -> verify -> ExternalAudioDecoder` 链路。
- [x] 导出消费者：V7 清单（经 `V7ProgramParser` 校验）、`define` 预设、扁平指令（经 `V7FlatSpecParser` 校验）和 KubeJS 片段（经真实 Facade 签名与回读校验）支持 GUI 应用前逐字段替换/合并差异预览模态窗、按目标隔离草稿会话与统一覆盖确认、失败零污染保护及不可用原因提示。
- [x] 模块与权限：验证可选 `StudioMediaHostSpi` 缺席、`core-bus` / `core-lite` 两类底座及 `FAULT_QUARANTINED` 隔离只读锁定（拦截临时编辑、导入、草稿写入/删除与预览，保留只读浏览与文本导出）。

### 2.5 轨道 A 分阶段推进表（Stage C1 — C4）

| 阶段 | 核心目标与交付物 | 退出门禁（Exit Criteria） | 自动化验收 | 实机核验 |
| :--- | :--- | :--- | :--- | :--- |
| **C1** | **主页面概览控制中心升级与接入补齐**：仅主页面应用控制中心/圆盘/等高线主视觉；补齐性能监控卡、账号认证类型识别（含隐私遮罩）、光影包运行态活跃检测（`IrisApi.isShaderPackInUse()` 可选软探针）、环境摘要与「打开 Studio」入口；为 `:epiphy-worldops` 补齐 `PanelDomainStatus` / `PanelSectionContributor` 注册；从 `调试遥测` 移除旧静态 Studio 卡片。 | 现有 `组件设置` / `注入拓扑` / `调试遥测` 布局无回归；账号检测零 Token 读取与零外网请求；低频采样无每帧分配；概览模块计数与已注册模块域完全一致。 | `CODE_VERIFIED` | `VERIFIED_ON_HOST` *(1.20.1 Forge 客户端截图与交互复核)* |
| **C2** | **Studio 契约升级与独立 `EpiphyStudioScreen` 骨架 + 核心可视化控件**：扩展 `StudioParamSpec`（含 `GroupHeader`）与 `triggerPreview` / `stopPreview`；独立成窗；实现 `ColorPickerWidget`（HSVA 光谱/灰度/透明度）、`BlockItemPickerModal`（图标/翻译搜索/准星与主手拾取）与 `AudioBrowserModal`（三源浏览/原版字幕翻译/本地试听）。 | 窗口开关与草稿状态管理单测全绿；`epiphy-api` 零 MC/GL 依赖；音频试听遵循 `SoundEngineLoadEvent` 清理契约。 | `CODE_VERIFIED` | `VERIFIED_ON_HOST` *(1.20.1 Forge 客户端控件交互复核)* |
| **C3** | **全模块可视化编辑器、冲突仲裁与实时预览落地**：重做 `surface2d.hud` 透明拖拽画布、`surface2d.block` 准星实时预览（并补齐 `Surface2DBlockTracker` 的 `nearest / latest / stagger` 多发射源冲突仲裁）、`fx3d.world` 脚下/准星循环试播、`fx3d.point_instance` 3D 旋转预览与通俗预设管理、`audio.field` 衰减曲线图与 3D 现场试播及外部音频定义；补齐 `fx3d.item`、`world.ops` 与 `object_model` 接入、双向导入回填与磁盘草稿箱。 | S3.5-C 四项验收条件全部打勾；`MIG-GUI-005` 结项为 `VERIFIED`；画布正逆投影与往返导入导出精度单测通过；草稿箱拒绝 `saves/` 路径。 | `CODE_VERIFIED` | `PARTIAL_HOST_VERIFY` *(已完成单机预览复核；大目录滚动与光影并发压测归入 C4)* |
| **C4** | **治理 UI 收尾、可见性收紧与基线归档**：接入服务端受控玩家权限树 C2S/S2C 协议与 UI、`owner` 封禁、`PresetRegistry` 切换与 `MIG-GUI-004` CoreMod 脚本声明独立呈现；实装光影活跃态分层降级保护；收紧控制总线阶段三与 `epiphy-surface2d` 内部可见性；记录实机五元组性能基线。 | 伪造非 OP 越权 C2S 报文无头安全单测全拦截；`MIG-GUI-004` 结项为 `VERIFIED`；全仓 `clean check build` 与双语零死键门禁通过；补齐客户端五元组实机性能与 Oculus/Iris、ModernUI 共存核验。 | `PENDING` | `NOT_RUN` *(C4 收官必选项)* |

---

## 3. 轨道 B：EOM 面向行为类编译器（Behavior-Oriented Compiler）

> [行为分叉与热编辑设计提案](eom-behavior-forking.md)讨论如何在未知 GUI 已加载后按需生成执行版本，以及如何在 NeoForge 与 Fabric 上验证。提案不改变下表的里程碑状态。

### 3.1 设计哲学与核心定位

当前 EOM 的 `@V7Envelope` + `@EomNode` 机制解决了受管 Mixin 的准入仲裁、方法级熔断与运行期撤销问题，但开发体验仍受限于 Sponge Mixin 自身的样板语法与表达边界（Java 单继承限制、按单一宿主类割裂文件、`mixinPackage` 类加载禁区隔离、难以安全表达方法内局部块 `try-finally` 守卫或跨锚点无堆分配栈帧状态）。

下一代 EOM 定位为**「在保留原生 Mixin 零方言写法的基石上，于 EOM 内完整实现多继承，并将常用高级字节码操作统一纳入双路后端与默认治理」的类编译器体系**：

1. **Mixin 能力零方言 + 超越边界直走受管 ASM（双路后端按能力分流）**：
   - **Mixin 能力零方言（No Dialect）**：凡是 Sponge Mixin 与 `MixinExtras` 原生能够表达的操作，在行为类中**原样使用官方注解与语义**（`@Inject`、`@At`、`@Slice`、`@WrapMethod`、`@WrapOperation`、`@WrapWithCondition`、`@ModifyReturnValue`、`@ModifyExpressionValue`、`@ModifyVariable`、`@ModifyArg`、`@ModifyReceiver`、`@Local`、`@Shadow`、`@Accessor`、`@Invoker`），不发明换皮别名注解；由 **Mixin Lowering 后端**降级生成位于 `<mixinPackage>.generated` 下的标准受管 Mixin 桥接源码，复用 Mixin AP 自动产出 `refmap`；
   - **受管 ASM 字节码后端**：针对 Mixin 无法达成或会产生每帧短命堆对象分配的高级操作（如方法内连续多指令块 `try-finally` 栈守卫、跨宿主强类型实例状态字段与接口织入、同帧栈帧局部变量槽扩充、受栈平衡校验的局部多指令块条件跳过、具名逻辑锚点有序分发桩，以及多继承成员的字节码静态展平），统一经纯 Java 17 中间表示 **`EomBehaviorIR`**（归属 `:epiphy-object-model`）编译为受管 ASM 织入指令，且其点位选择器继续复用官方 `@At` / `@Slice` 表达；
   - **默认受 EOM 接管与统一运行期治理**：行为语法下的织入方法默认自动纳入 EOM 管理（自动分配 `EomFastGate` 整数槽、推导物理宿主锚点指纹与默认故障策略），`@EomNode` 仅在需要显式覆写排序依赖、封存槽位、指定业务语义 `targetPoint` 或绑定 `faultGroup` 时按需附加；Mixin 路、受管 ASM 路与手写受管 Mixin 共享同一套五档主权仲裁、Kahn DAG 排序、双锁存器熔断复位与控制总线运行期撤销。
2. **在 EOM 中完整实现多继承（脱离 Java 单继承与 `interface` 语法限制）**：
   - 多继承作为 EOM 对象模型的一等公民完整实现，不退化为受限于无实例字段与 `public default` 方法的 Java `interface` 拼装；
   - 可继承的 EOM 行为基类与特质均支持以真实 Java `class` / `abstract class` 承载实例状态槽、`@Shadow` 宿主映射、`private` / `protected` 方法及各类织入钩子，采用**显式 Traits / DAG 组合模型（放弃隐式 `nextSuper` 接力）**统一驱动字节码静态展平与冷路径 `CompiledObjectGraph` 求值，并完整支持槽位环境单态化、`alias / rebind` 自调用显式分离与跨模块（Cross-Jar）二进制继承。
3. **词义与 V7 保持一致，行为体保持强类型命令式 Java 17**：
   - 治理元数据词义（`owner`、`programId`、`targetPoint`、`sovereignty`、`intrusiveness`、`faultPolicy`、`faultGroup`、`before` / `after`、`sealedSlots`）与 V7 协议体系保持一致；
   - 行为方法体维持直观、强类型、可断点调试的命令式 Java 17 代码；自定义源文件的独立 DSL（如 `.eom` 文件）暂不立项，仅在 `EomBehaviorIR` 层保留远期解析器接入契约。
4. **独立 GUI 行为检视界面与现有受管 Mixin 长期并行**：
   - **手写受管 Mixin 并行保留**：`@V7Envelope` + `@EomNode` 继续作为精细指令级插桩补充与存量标准 Mixin 零改写接入通道，不废弃；
   - **新开专属 GUI 检视界面**：在控制台体系内新增面向行为语法的专属检视界面，完整展示每个行为单元的继承拓扑图、槽位单态化与覆写/自调用溯源（`ModificationChain`）、阶段 A 支配图白盒决策链（`ArbitrationTrace`）、跨宿主织入落点及 `MIXIN / ASM` 后端通道状态，同时与现有「EOM 受管注入链」「Mixin 宿主共存图」共享底层槽位计数并支持双向枢轴跳转。

### 3.2 编译管线架构

```mermaid
flowchart TB
    J17["Java 17 独立面向行为前端（位于 mixinPackage 之外 · 默认受管）<br/>@EomBehavior · 完整多继承基类/@Parent · 原生 Mixin/MixinExtras 注解（零方言） · 正交高级 ASM 注解"]
    FUT["独立源文件语法前端（远期预留 · 现阶段不做）"]
    RAW["现有手写受管 Mixin（长期并行保留）<br/>@V7Envelope + @EomNode + @Mixin（底层精细补充 & 存量无损接入）"]

    IR["统一中间层 EomBehaviorIR（纯 Java 17 · :epiphy-object-model）<br/>宿主签名校验 · Traits/DAG 显式组合与槽位单态化 · alias/rebind 绑定 · 跨 Jar 字节码搬运 · named/mapped 双键固化"]

    B_MIXIN["Mixin Lowering 后端（MixinLoweringEmitter）<br/>向 mixinPackage.generated 生成受管 @V7Envelope/@Mixin 桥接类与纯 ASM 空壳载体<br/>经 Mixin AP 自动生成 refmap"]
    B_ASM["受管 ASM 字节码后端（AsmBehaviorWeaver）<br/>preApply 类结构扩展 + postApply 局部块变换/@Parent 静态重写/原版异常剥离"]

    RT["统一 EOM 运行期与跨环境检视底座<br/>EomPlanCompiler 支配图/SCC/核仲裁 & ArbitrationTrace · EomFastGate 双锁存器整数槽 · ControlBus 撤销"]
    GUI["控制台专属 GUI 行为检视界面（经 CoreEomPanelContributors 纯数据接入）<br/>继承 DAG 与槽位/覆写/自调用溯源（ModificationChain） · 白盒决策链（ArbitrationTrace） · 双向枢轴联动"]

    J17 --> IR
    FUT -. "远期预留 SPI" .-> IR
    IR -- "原生可表达的常规钩子与访问器" --> B_MIXIN
    IR -- "超越 Mixin 边界的高级操作与多继承展平" --> B_ASM
    B_MIXIN & B_ASM & RAW --> RT
    RT --> GUI
```

### 3.3 高层面向行为核心能力与底层衔接规范

#### 1. 常用字节码操作分层矩阵（原生 Mixin 零方言 + 高级受管 ASM）

| 能力层级 | 使用的注解 / 语法 | 覆盖的字节码场景与运行期保护设计 | 选路后端 |
| :--- | :--- | :--- | :--- |
| **方法边界与流控（零方言）** | 官方 `@Inject`（`@At("HEAD" / "RETURN" / "TAIL")`，含 `cancellable`） | 方法首尾观察、前置条件短路、返回值读取；生成桥接调用保持原始参数传递，热路径不构造额外结果包装对象。 | **Mixin 后端** |
| **整方法与调用点环绕（零方言 + 异常剥离）** | 官方 `@WrapMethod`、`@WrapOperation`、`@WrapWithCondition` | 整方法包裹、方法内 `INVOKE` / `FIELD` / `NEW` 环绕替换与条件门控（替代排他的 `@Redirect`）。**升级异常归属剥离**：在 `postApply` 围绕 `original.call(...)` 拆分前置/后置异常表区间，仅包装体自身异常计入 `EomFastGate` 熔断，原方法抛出的业务异常原样向上透传。 | **Mixin 后端 + ASM 异常表精细拆分** |
| **值变换与局部变量读取（零方言）** | 官方 `@ModifyReturnValue`、`@ModifyExpressionValue`、`@ModifyVariable`、`@ModifyArg`、`@ModifyReceiver` + `@Local` | 返回值、中间子表达式、入参、调用接收者及局部变量的改写或只读捕获（新语法内禁用按脆弱槽位序号盲捕的 `LocalCapture`）；旁路或熔断时原样退回输入值。 | **Mixin 后端** |
| **宿主私有成员访问（零方言）** | 官方 `@Shadow`、`@Accessor`、`@Invoker` | 类型安全读写宿主私有字段或调用私有方法，编译期静态核验签名，运行期无反射调用。 | **Mixin 后端**（跨包/特殊签名由 ASM 桥接补齐） |
| **局部多指令块 `try-finally` 守卫** | **`@ScopedAround`**（起止点复用 `@At` / `@Slice`） | 解决 `@WrapOperation` 只能包单条指令、分裂 `BEFORE/AFTER` 两个 `@Inject` 在提前 `return` 或抛错时漏跑清理导致 `PoseStack`/FBO/裁剪栈泄漏的痛点：直接在局部指令区间外织入真实 JVM `TryCatchBlockNode`（`try-finally`），共用同一 `slotId` 门控。 | **受管 ASM 后端** |
| **跨宿主强类型实例状态与契约织入** | **`@WeaveState`** / **`@WeaveContract`** | 向一个或多个宿主类织入带唯一命名空间前缀（`epiphy$eom$<owner>$<prog>$<field>`）的私有字段与手写公开契约接口 Getter/Setter，业务侧通过接口强类型读写基本类型与对象状态，无外部 `WeakHashMap` 查表与装箱，随宿主实例自然回收。 | **受管 ASM 后端**（`preApply` 结构织入） |
| **同帧无分配局部变量槽** | **`@FrameSlot`** | 直接在目标方法 `MethodNode.maxLocals` 末尾申请真实 JVM 栈帧局部变量槽（`ILOAD`/`ISTORE`/`ALOAD`/`ASTORE`），供同一次方法调用内的多处钩子共享中间布尔标记、数值或引用，避免高频渲染钩子使用 `@Share` 时每次进入方法分配 `LocalRef` 堆对象。 | **受管 ASM 后端** |
| **受验局部多指令块条件跳过** | **`@SkipRegion`** / **`@CatchGuard`** | 在静态校验起止锚点操作数栈高度平衡、无跨界未初始化 `NEW` 引用且不破坏后续局部变量定值支配关系的前提下，织入受 `EomFastGate.isSlotActive(slotId)` 门控的条件跳转（校验不通过则拒绝编译/织入并报错），为后续行为分叉的局部短路奠定静态验证基础。 | **受管 ASM 后端** |
| **具名逻辑锚点与有序分发桩** | **`@AnchorPoint`** | 在高竞争汇合点织入紧凑有序分发桩，按 `EomPlanCompiler` 阶段 B 的 `before / after` Kahn DAG 拓扑序生成扁平静态调用序列，同步在真实字节码层打通 `injectionRedirects`。 | **受管 ASM 后端** |

#### 2. EOM 完整多继承机制（确定性 Traits / DAG 模型）

1. **真实 `class` / `abstract class` 成员承载与 `@Parent` 静态重写**：
   - 可被继承的 EOM 基类直接编写为标准 Java `class` / `abstract class`，完整支持实例状态槽（含初始值表达式）、原生 `@Shadow` 字段、`private` / `protected` 辅助方法、抽象契约方法与织入钩子；
   - 子类除可直接 `extends` 主父类外，对其余父类通过 `@Parent ParentB b;` 声明强类型成员引用，在不借助 `--add-opens` 侵入 `javac` 内部 AST 的前提下原生通过标准 Java 17 类型检查并获得完整 IDE 补全与重构支持；
   - 在编译与 ASM 织入阶段，`@Parent` 字段不产生运行期包装实例，字节码中所有经由 `this.b.*` 的字段读写与方法调用均被静态重写为对当前同一目标实例（`ALOAD 0`）上展平成员的直接指令访问，运行期无动态代理与反射。
2. **显式冲突消歧与放弃 `nextSuper` 后的三层确定性去重**：
   - 放弃将菱形继承隐式压平为单链的 `nextSuper`（不再让 `A` 的 `super` 静默指向兄弟 `B`），统一驱动**字节码行为多继承展平**与**冷路径 `CompiledObjectGraph` 求值**；
   - 当两个无继承关系的并列父类同时覆写了同一独占方法/槽位且子类未显式声明 `use` / 覆写消歧时，编译期直接报错并输出完整冲突来源链，禁止依赖声明顺序静默吞没分支实现；
   - 子类使用 `@Override` 覆写父级钩子且未重贴注入注解时，显式沿用被覆写父钩子的目标点位与治理元数据；若重贴了不一致的目标点位则编译期报错；
   - **菱形基类去重按调用性质拆分为三层机制**：
     1. *生命周期、事件与增量钩子（如 `onInit`、`onTick`、`collectStats`）*：以声明式 DAG + 阶段拓扑排序组合，`Base` 节点在图中唯一存在且排在 `A`、`B` 之前，静态保证只执行一次（释放/销毁按逆拓扑序执行）；
     2. *需要共享 `Base` 返回值的命令式方法（`Combinator` 可变性分层约束）*：沿用 EOM 汇合归约语义，先单次求值 `Base::m()` 得到 `baseValue`，再喂给 `A` 与 `B` 并由 `Combinator` 归约合并；为防止 JVM 可变引用对象的原地污染与别名失效，编译期按类型分层拦截：
        - **不可变白名单**（原始类型、装箱基本类型、`String`、`Enum`、全不可变字段 `record` 与显式 `@ImmutableValue`）直接共享引用；
        - **可变对象**（如 `List`、`Map`、`CompoundTag`、`ItemStack`）须显式提供分支隔离拷贝器（`fork`）以执行副本三路合并，或限定分支只读 `baseValue` 并返回增量 `Delta` 交由归约器统一应用；
        - **未声明隔离策略的普通可变引用**编译期直接拒绝走并列 `Combinator`，引导改用阶段 B 的线性管道（`before / after` 串行就地修改）；调试与测试态附带同址引用（`==`）污染校验；
     3. *普通显式 `superOf(Parent.class, ...)` 调用与静态逃逸边界*：编译器在 IR 调用图上执行静态菱形汇聚检查，精确覆盖直接调用链、`@Parent` / `superOf` / 私有辅助链与未逃逸出当前栈帧的局部 Lambda，若两条分支同时汇聚到同一 `Base::m` 默认报错（或要求显式标注 `@AllowRedundantBaseCall`）；若 `Base` 调用被打包进逃逸 Lambda、接口回调或反射路径，则输出 `UNVERIFIABLE_DIAMOND_ESCAPE` 保守诊断（默认警告，严格模式阻断），并在开发/测试态（或 `@SingleBaseInvocation` 标注点）提供轻量帧重入探针，生产热路径不引入全局重入锁表。
3. **状态归槽与统一环境特化（`[σ, ρ]` Monomorphization）**：
   - 共同基类 `Base` 的共享状态归入具名状态槽，各分支的 `private` 字段按 `<DeclaringClass>$<field>` 命名空间隔离；
   - 编译器将 `Base` 的辅助方法视为关于**统一绑定环境 `[σ, ρ]`**（槽位绑定表 $\sigma$ + 自调用重绑定表 $\rho$）的参数化模板 `Base::helper[σ, ρ]`：
     - 当 `A`、`B` 环境一致（$\sigma_A = \sigma_B$ 且 $\rho_A = \rho_B$）时仅生成一份方法体，无代码膨胀；
     - 当 `Child` 对 `B` 的槽位执行重映射隔离（$\sigma_A \neq \sigma_B$，如 `cooldown -> cooldown_b`）或对 `B` 执行 `rebind`（$\rho_A \neq \rho_B$）时，在字节码生成期分别为 `A`、`B` 单态化为 `Base::helper[σ_A, ρ_A]` 与 `Base::helper[σ_B, ρ_B]`（ASM 直接重写槽位访问与自调用目标指令，无运行期查表开销）；
     - 此时外部直接调用 `Child.helper()` 触发**编译期歧义错误**，强制 `Child` 显式表态（`use A::helper` / `use B::helper`、手动组合重写，或将 `B` 收敛为具名子组件）。
4. **`alias` 与 `rebind` 显式分离（Open Recursion vs 封闭自调用及传播边界）**：
   - 当 `B` 覆写了 `m()` 且 `B` 内部存在 `this.m()` 自调用，而 `Child` 通过 `use A::m` 解决冲突时，显式提供两种操作符，拒绝隐式猜测：
     - **`alias B::m as b_m`（浅别名 · 开放递归）**：严格遵循 Traits 语义，仅暴露 `b_m` 调用入口，不改写 `B` 内部的 `this.m()`，`Child.baz()` 动态分派到 `Child` 最终解析出的 `m()`（即 `A::m`），保留模板方法多态能力；
     - **`rebind B::m as b_m`（深重绑定 · 封闭自调用）**：按统一环境 `[σ_B, ρ_B]` 静态改写 `this.m()` 至 `this.b_m()`，保护跨 Mod 独立作者的内部不变量不被静默劫持。其**词法传播边界**明确为：覆盖 `B` 自身声明的全部方法体（含间接链 `B::baz -> B::qux -> this.m()` 及 `B` 内部合成 Lambda / 桥接方法）与 `B` 继承链上涉及 `this.m()` 的祖先方法体（按 `Base::helper[σ_B, ρ_B]` 特化）；硬边界止于此，**不越界传播**至 `A` 的方法体、`Child` 自身新写的方法体或外部类调用 `child.m()` 的调用点。
   - **安全默认与白盒记录**：`B` 内部非开放的私有/包内辅助方法默认按词法静态绑定，不参与开放递归；对公开可覆写方法，凡扫描到被替代分支内部存在 `this.m()` 自调用点，编译器要求显式指定 `alias` 或 `rebind`，并在 `ModificationChain` 中固化记录 `SELF_CALL_RESOLUTION`（标明 `OPEN_RECURSION` 或 `CLOSED_REBIND`、环境特化签名 `[σ, ρ]` 及最终目标）。
5. **抽象行为基类与具体生效单元隔离 + 宿主类型协变**：
   - 严格区分**抽象行为基类（`abstract`，仅提供可继承状态、方法与钩子模板，自身不独立注册织入）**与**具体行为单元（实际参与注册与织入的终点）**，防止基类与子类同时织入父子宿主（如 `Screen` 与 `AbstractContainerScreen`）造成同一逻辑重复触发两次；
   - 支持宿主类型窄化协变（父类面向 `Screen`，子类面向派生宿主 `AbstractContainerScreen` 时在编译期验证子类型关系并安全窄化绑定），亦支持单个子类聚合面向多个不同宿主类的父级行为模块并按目标宿主分组展平。
6. **跨模块（Cross-Jar）二进制 IR 与字节码可移植继承**：
   - 每个可继承 EOM 基类在编译产物中输出结构化 `EomBehaviorIR` 元数据，并保持编译后 `.class` 方法体可由下游编译/织入期 ASM 读取、重映射宿主与成员符号后合入下游子类，不依赖同轮 `javac` 源码树，保证跨模块 Jar 多继承与模块内多继承语义一致。
7. **运行期分支旁路保护**：
   - 展平节点保留祖先来源归属；运行期旁路某条中间分支钩子时不影响另一存活分支共享的菱形基类状态与基类钩子。

#### 3. 阶段 A 仲裁数学完备性与白盒决策链（`ArbitrationTrace` + `ModificationChain`）

针对现行 `EomPlanCompiler` 阶段 A 在多方互斥下存在的四类数学缺陷——`replacesUnits` 越级与温和度组合构成的 Condorcet 三角环（$A \succ B \succ C \succ A$）、`exclusiveSlot` 线性扫描受注册顺序影响、两阶段串行淘汰遗留“败者幽灵”（被更强节点淘汰的节点此前已杀掉无关第三节点）、以及 `ISOLATED / SEALED` 同主权互杀与未入围节点幽灵护盾——阶段 A 统一重构为**有向支配图核求值模型**：

1. **保留 `replacesUnits` 越级语义，建立统一有向支配图 $G=(V,E)$**：
   - 保留 `replacesUnits` 在 `REWIRE` 场景下跳过温和度比较的必要越级能力；
   - 将 `exclusiveSlot`、`conflictsWith`、`replacesUnits` 与 `isolatedSlots / sealedSlots` 四类互斥关系在单张有向支配图 $G=(V,E)$ 中统一建模（边 $u \to v$ 表示 $u$ 严格支配 $v$），不再拆分为先后串行的多轮淘汰。
2. **Tarjan SCC 缩点 + 环内确定性破环 + 唯一核（Kernel）求值**：
   - 对 $G$ 运行 Tarjan 强连通分量（SCC）分解，将其压缩为严格无环的缩点 DAG；
   - 若某非平凡 SCC（$|C| > 1$）内部存在真实环（如 Condorcet 三角环或对称护盾互杀），按严格全序（主权等级 > 仲裁权重 > 温和度 > `unitId` 字典序，或在 `FAIL_ON_CYCLE` 模式下显式报错）执行与注册顺序无关的确定性破环，并记录破环事件；
   - 在无环支配图上按逆拓扑序计算 von Neumann–Morgenstern **唯一核（Kernel）**：只有最终入围核中的胜出节点才行使淘汰权与护盾生效权，已被更强节点淘汰的败者不产生“败者幽灵”或“幽灵护盾”，保证任意注册排列下输出同构。
3. **完整白盒决策链与修改链（`ArbitrationTrace` + `ModificationChain`）**：
   - `ArbitrationTrace` 逐条记录每个节点的入围/淘汰因果（支配边来源、胜出节点、`replacesUnits` 越级命中、SCC 破环点、兜底 `TIE-BREAK` 依据）；
   - `ModificationChain` 记录多继承展平与字节码织入后的完整溯源（槽位单态化映射 $\sigma$、覆写消歧来源、`SELF_CALL_RESOLUTION` 开放/封闭绑定结果与最终 `MIXIN / MANAGED_ASM` 落点）；
   - 两者均沉淀于纯 Java 17 `EomInspectionSnapshot`，支持离线 JSON 导出与控制台可视化检视。

#### 4. 构建编译衔接、双键映射固化与织入阶段分工

1. **脱离 `mixinPackage` 与防 Sponge Mixin AP 误抓**：手写 `@EomBehavior` 与多继承基类全部置于普通业务包（`mixinPackage` 之外）且**不直接标注 `@Mixin`**，避免同进程 Sponge Mixin AP 在多继承展平与 ASM 剥离前误抓原始类报错；行为处理器展平后仅向 `<mixinPackage>.generated` 生成内部 `@V7Envelope` / `static @Mixin` 桥接类（纯 ASM 目标宿主则生成零注入方法的空壳载体 `@Mixin` 以复用标准 `EomMixinPluginBase` 类加载回调与栈帧重算，无需额外 CoreMod）。
2. **遵守 `compileKotlin ➔ compileJava` 单向编译顺序**：凡需被同模块 Kotlin 或外部业务代码直接引用的类型（如 `@WeaveContract` 接口、原生 `@Accessor` / `@Invoker` 接口及行为类自身）均作为手写源码存在；注解处理器不生成需要同模块 Kotlin 代码反向 `import` 的公开类型。
3. **编译期双键映射固化与锚点治理对齐**：编译期在纯 Java 17 内读取构建产出的 TSRG/映射表，将 ASM 织入清单的目标符号同时固化为 `named`（开发态）与 `mapped`（混淆态）双键，运行期无需解析全局映射文件；默认受管节点自动计算规范物理锚点指纹（`canonicalHostAnchor`），同时支持显式指定语义 `targetPoint` 与存量手写 `@EomNode` 在同一仲裁组内协同。
4. **`preApply` 与 `postApply` 严格分工**：`preApply` 仅执行无损类结构扩展（`@WeaveState` 字段与 `@WeaveContract` 接口方法添加，不改动宿主既有方法指令流与局部变量槽位）；方法体内部的局部块变换、门禁织入与穿透 Mixin/MixinExtras 合成转发调用的锚点匹配统一在 `postApply` 完成，所有生成源码与 ASM 字节码均保留源文件名与行号映射。

#### 5. 专属 GUI 行为检视界面与三视图联动

- **新增专属行为检视界面**：在遵循控制台顶栏固定 4 分区及工程宪章 §7 纯基座 SPI 红线的前提下，新增面向行为语法的专属检视界面（若作为 `注入拓扑` 平行一级数据源视图接入，须同步改造现行工具栏分段器半宽限制以防小窗文字截断；或作为控制台内一键唤起的独立行为检视子屏），集中展示：
  1. 具体行为单元的 **Traits / DAG 继承拓扑图与阶段 A 支配图白盒决策链（`ArbitrationTrace`）**；
  2. **展平状态槽位单态化（$\sigma$）、覆写消歧与 `alias / rebind` 自调用溯源表（`ModificationChain`）**；
  3. **跨宿主织入落点与双后端通道标签（`MIXIN` / `MANAGED_ASM`）**，支持按整个行为单元或单个织入节点执行旁路开关与熔断复位。
- **跨视图共享槽位与双向枢轴跳转**：概览页「活跃注入槽」严格按底层真实分配的 `EomManagedNodeDescriptor` / `slotId` 计一次，不因多视图重复计数；在既有「EOM 受管注入链」与「Mixin 宿主共存图」中保留行为语法生成的底层节点并标注 `[Behavior]` 来源徽标，通过 `PanelTopologyPivotLink` 实现三视图间一键交叉定位；全部检视数据先沉淀于纯 Java 17 `EomInspectionSnapshot`，再经 `epiphy-core` 的 `CoreEomPanelContributors` 转换为 `:epiphy-api` 纯数据视图模型。

### 3.4 轨道 B 分阶段推进表（Stage E0 — E4）

| 阶段 | 阶段名称 | 核心目标与交付物 | 退出门禁（Exit Criteria） | 自动化验收 | 实机核验 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **E0** | **阶段 A 支配图重构、管线冒烟与 `EomBehaviorIR` 确定性多继承核** | 在纯 Java 17 `:epiphy-object-model` 内将阶段 A 重构为统一有向支配图 + Tarjan SCC + 唯一核求值并产出 `ArbitrationTrace`；先行完成同进程/分步 `javac` + Mixin AP `refmap` 衔接、纯 ASM 空壳载体 `@Mixin` 回调及编译期 TSRG 双键映射最小证伪实验；实现 `ir.EomBehaviorIR`、Traits/DAG 显式组合与冲突诊断器、槽位环境单态化（$\sigma$）模型、`alias / rebind` 自调用解析器、菱形重复调用静态检查与跨 Jar 二进制 IR 编解码（零 MC/Kotlin 依赖）。 | 支配图全排列置换测试、Condorcet 三角环确定性破环、零败者幽灵与对称护盾测试全绿；构建冒烟在开发态与混淆 Jar 下均验证 `refmap` 与载体回调有效；纯 Java 17 JUnit 覆盖菱形 DAG 单次去重、槽位隔离单态化与歧义拦截、`alias` vs `rebind` 自调用分派、并列覆写报错及跨 Jar IR 往返快照。 | `PENDING` | `N/A (pure-JVM)` |
| **E1** | **Java 17 零方言行为前端、默认受管与 Mixin Lowering 后端** | 实现 `mixinPackage` 外的行为前端（`@EomBehavior`、完整多继承基类与 `@Parent` 强类型引用、官方 Mixin/MixinExtras 注解零方言直写、默认 EOM 节点接管与 `canonicalHostAnchor` 推导、可选 `@EomNode` 精细覆写）、`javax.lang.model` 宿主签名与 `@Override` 钩子继承校验器，以及 `ap.MixinLoweringEmitter`（向 `<mixinPackage>.generated` 生成标准受管桥接源码并保留行号溯源）。 | 编译期精准报错宿主签名失配、非法钩子改绑与父子双跑风险；同模块 `compileKotlin ➔ compileJava` 混编通过；生成源码无热路径额外装箱，自动产出 `refmap` 并接入 `EomFastGate`，运行期行为与手写受管 Mixin 等价。 | `PENDING` | `NOT_RUN` *(需混淆包加载冒烟)* |
| **E2** | **受管 ASM 字节码后端、多继承展平与原版异常剥离** | 实现 `weave.AsmBehaviorWeaver`（严格按 `preApply` 结构扩展与 `postApply` 方法内变换分工）：落地 `@Parent` 零额外对象静态重写、槽位单态化指令重写、`alias / rebind` 自调用静态改写、跨 Jar 父类方法体搬运重映射、`@WeaveState` / `@WeaveContract`、`@ScopedAround` 局部块 `try-finally` 守卫、`@FrameSlot` 同帧局部变量槽、`@SkipRegion` 栈平衡校验局部跳过、`@AnchorPoint` 有序分发桩（打通 `before/after` 物理顺序与 `injectionRedirects`），以及 `@WrapMethod`/`@WrapOperation` 原版异常剥离熔断。 | 全部织入产物经 ASM `CheckClassAdapter` 栈帧与类型校验全绿；故障注入单测验证：包装体抛错触发单点/`faultGroup` 熔断、被包裹原方法抛错直通且 `faultCount == 0`、提前返回时 `@ScopedAround` 的 `finally` 必执行、菱形 DAG 钩子共同基类单次执行及 `rebind` 封闭自调用不越界。 | `PENDING` | `NOT_RUN` *(需真实客户端/服务端加载验证)* |
| **E3** | **跨宿主协同、专属 GUI 行为检视界面与真实模块实战** | 支持单 `@EomBehavior` 跨多宿主协同管理；扩展纯 Java 17 `EomInspectionSnapshot` 输出继承 DAG、`ArbitrationTrace`、`ModificationChain`（含槽位单态化与自调用绑定）与双后端落点，经 `CoreEomPanelContributors` 在控制台落地专属 GUI 行为检视界面及三视图双向枢轴跳转（无槽位重复计数、无小窗工具栏截断）；完成 `epiphy-core` 留存钩子自举与 Stage G1 2D GUI 安全接管实战接入，验证与现有手写受管 Mixin 并行共存。 | 专属 GUI 行为检视界面满足工程宪章 §7 纯基座零越界与双语门禁；实战功能通过故障回退、局部短路与多 Mod 共存回归；全仓无新增反射与动态代理。 | `PENDING` | `NOT_RUN` *(E3 收官必选项)* |
| **E4** | **开发者手册、宪章门禁收紧与远期语法接口固化** | 扩充 `docs/eom-guide-and-examples.md`（补充零方言行为写法、EOM 完整多继承、高级 ASM 原语及何时选用并行手写受管 Mixin 的选型指南）；在 `EngineeringCharterGuardTest` 与 `BytecodeSafetyGuardTest` 中固化新语法热路径无装箱/无委托对象分配门禁；固化 `EomBehaviorIR` 解析器 SPI 为远期独立源文件语法预留接入点。 | 文档对账与工程宪章门禁全绿；全仓 `./gradlew clean check build`（8 模块单测 + 9 子项目产物检查）与 ABI 字节码链接守卫全部通过。 | `PENDING` | `N/A (docs & gates)` |

---

## 4. 历史推进文档归档清单（2026-12-07 整理）

已完成或已由本总纲吸收剩余收尾项的历史推进文档已统一移入 `docs/archive/`，保留完整追溯记录而不与现行推进表混淆：

| 归档文件 | 归档标注 | 原定位与收尾去向 |
| :--- | :--- | :--- |
| [`docs/archive/native-mod-migration-plan.md`](archive/native-mod-migration-plan.md) | `ARCHIVED · TAIL_CONSOLIDATED` | Phase 4 原生模组迁移计划书。主体 9 子工程已落地；经代码核验，M4 未结项（GUI 接管 / 五元组性能报告）与 §5.5.4 光影活跃态自动降级已分别转入 GUI 接管规划与本文档 §2.4–§2.5；M5 旧档 JSON 导入器因纯 KubeJS 功能提供版正式 EOL 不再规划实现。 |
| [`docs/archive/rendering-subsystem-roadmap.md`](archive/rendering-subsystem-roadmap.md) | `ARCHIVED · COMPLETED` | KubeJS 原型期（`P0 ~ P3` / `PROTO v6`）渲染子系统路线图。历史原语验证已封版，现行能力全部由原生 V7 与 `:epiphy-surface2d` / `:epiphy-fx3d` 承载。 |
| [`docs/archive/surface2d-consolidation-and-control-panel-roadmap.md`](archive/surface2d-consolidation-and-control-panel-roadmap.md) | `ARCHIVED · TAIL_CONSOLIDATED` | Surface2D 原生并入与控制面板阶段规范（Stage S0 — S5）。S0–S2、S3 主体与 S3.5 四视图/归源已完成；剩余 S1 冲突模式补全、S3 治理 C2S/单测、`:epiphy-worldops` 控制台注册、S3.5-C / S4 / S5 独立 Studio 与验收项已全部整合至本文档 §2.4–§2.5。 |
| [`docs/archive/kubejs-issue-history.md`](archive/kubejs-issue-history.md) · [`docs/archive/proto_v6_schema.json`](archive/proto_v6_schema.json) | `ARCHIVED · KUBEJS_SCRIPT_EOL` | 既有纯 KubeJS 原型期问题记录与旧版 `PROTO v6` 协议归档（注：[`docs/kube-mods-rhino-es5-es6-compatibility.md`](kube-mods-rhino-es5-es6-compatibility.md) 因 KubeJS 调用原生 Mod 长期受支持仍保留在活跃 `docs/` 目录）。 |

---

## 5. 已知边界（Known Limitations）

1. **EOM 行为编译器不替代所有底层字节码场景**：极特殊的指令级重定向、与外部 Mod 强绑定的非标准 MixinExtras 组合或需要精细操作局部帧栈的场景，仍应直接使用并行的手写受管 Mixin（`@V7Envelope` + `@EomNode`）通道，不强行过度抽象。
2. **受管 ASM 后端的混淆映射依赖**：在 1.20.1 Forge 生产环境中，受管 ASM 后端依赖编译期从 TSRG 提取并固化的 `named` / `mapped` 双键映射元数据定位混淆目标方法与字段；跨 Minecraft 版本或切换至 NeoForge / Fabric 平台适配层时需同步接入对应编译期映射源。
3. **第三方 IDE 插件补全边界**：手写 `@EomBehavior` 与多继承基类位于 `mixinPackage` 之外且不直接标注 `@Mixin`（防止同进程 Sponge Mixin AP 在多继承展平前误拦截），因此第三方 IDE 的 Minecraft Development 插件可能不会对其中的 `@Inject(method = ...)` 目标字符串提供自动补全，由 EOM 注解处理器在 `javac` 编译期执行严格的宿主方法签名与锚点静态校验兜底。
4. **独立源文件语法（DSL）与远期行为分叉暂不立项**：在 Java 17 面向行为前端、EOM 完整多继承与双路后端经过真实业务验证前，不维护自定义 `.eom` 词法语法与 IDE 插件（仅保留 `EomBehaviorIR` 接入契约）；按需运行期分叉与热编辑提案（见 [`eom-behavior-forking.md`](eom-behavior-forking.md)）待本轨道前置能力落地后再按实验顺序推进。
5. **账号认证状态识别的客户端本地边界**：主页面展示的正版 / 离线 / 第三方外置认证标识仅基于客户端本地会话对象与启动参数特征推导，不发起远程验证请求，仅作运行状态提示，不作为服务端鉴权依据。
