# Epiphy 下一阶段演进总纲：控制台与独立 Studio 补完、EOM 行为类编译器及遗留收尾推进表

> **文档定位**：承接原生化迁移与基础控制面板阶段收官后的下一阶段工程推进总纲，集中记录三大核心推进事项与历史规划收尾项：
> 1. **控制台主页面升级与独立 `EpiphyStudioScreen` 可视化创作台**（含原 `S3 / S3.5 / S4 / S5` 遗留收尾项整合）；
> 2. **EOM 面向行为类编译器**（Java 17 前端 + 统一中间层 `EomBehaviorIR` + Mixin / 受管 ASM 双路后端，原生支持多继承与跨宿主统一管理）；
> 3. **与 2D 全域 GUI 安全接管规划的协同推进节奏**（详见 [`surface2d-gui-takeover-and-v7-preset-roadmap.md`](surface2d-gui-takeover-and-v7-preset-roadmap.md)）。
>
> **状态**：`ACTIVE_ROADMAP`（现行唯一主推进文档；已完成的历史迁移与阶段规划已统一归档至 `docs/archive/`）。  
> **关联现行规范**：[`.agent/rules/epiphy-engineering-charter.md`](../.agent/rules/epiphy-engineering-charter.md) · [`docs/control-bus-architecture-proposal.md`](control-bus-architecture-proposal.md) · [`docs/eom-guide-and-examples.md`](eom-guide-and-examples.md) · [`docs/surface2d-gui-takeover-and-v7-preset-roadmap.md`](surface2d-gui-takeover-and-v7-preset-roadmap.md) · [`docs/migration-ledger.md`](migration-ledger.md)  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

---

## 1. 整体三条演进轨道与衔接关系

```mermaid
flowchart LR
    A["轨道 A · 控制台主页面 & 独立 Studio<br/>概览实用监控 · 独立 EpiphyStudioScreen · 全模块可视化编辑器<br/>（同步清零原 S3 / S3.5-C / S4 / S5 收尾项）"]
    B["轨道 B · EOM 面向行为类编译器<br/>Java 17 前端 · 统一 EomBehaviorIR · 多继承 Trait<br/>Mixin + 受管 ASM 双路后端 · 与现有受管 Mixin 并行"]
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

独立 `EpiphyStudioScreen` 窗口与全模块 8 能力（`surface2d.hud`、`surface2d.block`、`fx3d.world`、`fx3d.point_instance`、`fx3d.item`、`audio.field`、`world.ops`、`object_model`）可视化控件、沙盒预览、双向导入导出与磁盘草稿箱已全部落地并通过对应消费者自动化验收。

**验收条件**

- [x] 模块能力：`surface2d.block`、`surface2d.hud`（含图元节点模板与轨道）、`fx3d.item`、`fx3d.world`、`fx3d.point_instance`、`audio.field`、`world.ops` 与 `object_model` 覆盖公开操作和可视化输入。
- [x] 音频资产：原版/模组注册音源（含本地化字幕/分类）、本地 `file:` 及别名和服务端 `server:`（OP 门控异步扫描与报价）支持可视化浏览、试听并往返保留；服务端 MP3 场景已验证 `transfer -> verify -> ExternalAudioDecoder` 链路。
- [x] 导出消费者：V7 清单（经 `V7ProgramParser` 校验）、`define` 预设、扁平指令（经 `V7FlatSpecParser` 校验）和 KubeJS 片段（经真实 Facade 签名对齐）支持剪贴板导入回填与越界参数消毒。
- [x] 模块与权限：验证可选 `StudioMediaHostSpi` 缺席、`core-bus` / `core-lite` 两类底座及 `FAULT_QUARANTINED` 隔离只读锁定。

### 2.5 轨道 A 分阶段推进表（Stage C1 — C4）

| 阶段 | 核心目标与交付物 | 退出门禁（Exit Criteria） | 状态 |
| :--- | :--- | :--- | :--- |
| **C1** | **主页面概览控制中心升级与接入补齐**：仅主页面应用控制中心/圆盘/等高线主视觉；补齐性能监控卡、账号认证类型识别（含隐私遮罩）、光影包运行态活跃检测（`IrisApi.isShaderPackInUse()` 可选软探针）、环境摘要与「打开 Studio」入口；为 `:epiphy-worldops` 补齐 `PanelDomainStatus` / `PanelSectionContributor` 注册；从 `调试遥测` 移除旧静态 Studio 卡片。 | 现有 `组件设置` / `注入拓扑` / `调试遥测` 布局无回归；账号检测零 Token 读取与零外网请求；低频采样无每帧分配；概览模块计数与已注册模块域完全一致。 | `COMPLETED` |
| **C2** | **Studio 契约升级与独立 `EpiphyStudioScreen` 骨架 + 核心可视化控件**：扩展 `StudioParamSpec`（含 `GroupHeader`）与 `triggerPreview` / `stopPreview`；独立成窗；实现 `ColorPickerWidget`（HSVA 光谱/灰度/透明度）、`BlockItemPickerModal`（图标/翻译搜索/准星与主手拾取）与 `AudioBrowserModal`（三源浏览/原版字幕翻译/本地试听）。 | 窗口开关与草稿状态管理单测全绿；`epiphy-api` 零 MC/GL 依赖；音频试听遵循 `SoundEngineLoadEvent` 清理契约。 | `COMPLETED` |
| **C3** | **全模块可视化编辑器、冲突仲裁与实时预览落地**：重做 `surface2d.hud` 透明拖拽画布、`surface2d.block` 准星实时预览（并补齐 `Surface2DBlockTracker` 的 `nearest / latest / stagger` 多发射源冲突仲裁）、`fx3d.world` 脚下/准星循环试播、`fx3d.point_instance` 3D 旋转预览与通俗预设管理、`audio.field` 衰减曲线图与 3D 现场试播及外部音频定义；补齐 `fx3d.item`、`world.ops` 与 `object_model` 接入、双向导入回填与磁盘草稿箱。 | S3.5-C 四项验收条件全部打勾；`MIG-GUI-005` 结项为 `VERIFIED`；画布正逆投影与往返导入导出精度单测通过；草稿箱拒绝 `saves/` 路径。 | `COMPLETED` |
| **C4** | **治理 UI 收尾、可见性收紧与基线归档**：接入服务端受控玩家权限树 C2S/S2C 协议与 UI、`owner` 封禁、`PresetRegistry` 切换与 `MIG-GUI-004` CoreMod 脚本声明独立呈现；实装光影活跃态分层降级保护；收紧控制总线阶段三与 `epiphy-surface2d` 内部可见性；记录实机五元组性能基线。 | 伪造非 OP 越权 C2S 报文无头安全单测全拦截；`MIG-GUI-004` 结项为 `VERIFIED`；全仓 `clean check build` 与双语零死键门禁通过。 | `PENDING` |

---

## 3. 轨道 B：EOM 面向行为类编译器（Behavior-Oriented Compiler）

### 3.1 设计哲学与核心定位

当前 EOM 的 `@V7Envelope` + `@EomNode` 机制解决了受管 Mixin 的准入仲裁、方法级熔断与运行期撤销问题，但开发体验仍受限于 Sponge Mixin 自身的样板语法与表达能力局限（单继承、按宿主类割裂文件、大量手动描述符与 `CallbackInfo` 样板、难以直接表达跨方法协同或复合字节码织入）。

下一代 EOM 将定位演进为**「把 Mixin 与直接 ASM 字节码操作中大部分常用能力抬高为面向行为的高层编程模型」的类编译器体系**：

1. **统一中间层（`EomBehaviorIR`）+ 双路后端（Mixin + 受管 ASM）**：
   - 不强行把所有高级行为都硬塞进标准 Mixin 注解里，而是先编译为纯 Java 17 的统一中间表示 **`EomBehaviorIR`**（归属 `:epiphy-object-model`）；
   - **Mixin Lowering 后端**：能够自然、安全映射到 Mixin / MixinExtras / `@Accessor` 的常规行为，降级生成标准受管 Mixin 源码，自动复用 ForgeGradle Mixin AP 生成 `MCP <-> SRG` 的 `refmap` 与第三方生态兼容能力；
   - **受管 ASM 字节码后端**：超出 Mixin 原生能力局限的高级行为（例如跨类多继承状态与方法静态织入、复杂指令级局部块变换、多方法共享上下文编排、无需独立 `@Mixin` 壳的轻量织入），由 `EomBehaviorIR` 直接编译为受管 ASM 字节码变换指令（在 `EomMixinPluginBase` 织入阶段应用，并借助 SRG 映射表自动解析目标符号）；
   - **两条底层路径共享同一套运行期治理管线**：无论走 Mixin 后端还是受管 ASM 后端，最终都绑定到同一套 `EomFastGate` 整数槽、五档准入仲裁、Kahn DAG 排序、故障熔断、控制总线运行期撤销与 `EomInspectionSnapshot` 拓扑视图。
2. **词义与 V7 保持一致，但不硬追求声明式**：
   - 概念与元数据字段（`owner`、`programId`、`targetPoint`、`sovereignty`、`intrusiveness`、`faultPolicy`、`faultGroup`、`before` / `after`、`sealedSlots`）与 V7 协议体系保持统一词义，消除跨层术语割裂；
   - 行为体本身采用直观、强类型、可断点调试的**命令式 Java 17 逻辑**，不为了“声明式”而牺牲可读性与表达自由度。
3. **前端语法先以 Java 17 为主，独立语法未来再考虑**：
   - 现阶段聚焦 **Java 17 前端**（注解 + 行为特质接口/类 + 编译期注解处理器），直接获得 IDE 满血代码补全、静态类型检查、重构改名与精准行号调试；
   - 独立 DSL 语法（如 `.eom` 源文件）明确列为**远期预留项**，因为统一 `EomBehaviorIR` 天然将前端解析与后端降级解耦，未来接入独立前端不会动摇中后端架构。
4. **现有受管 Mixin 写法的长期定位（并行保留，不废弃）**：
   - **能力边界之外的底层补充**：用于极精细的指令级点位插桩、特殊 MixinExtras 组合或不适合抽象封装的罕见底层钩子；
   - **已有 Mixin 写法的无损迁移通道**：现有或外部标准 Mixin 仍可直接包裹 `@V7Envelope` + `@EomNode` 接入 EOM 治理，零改写成本，与新语法编译产物在同一仲裁与拓扑视图中无缝共存。

### 3.2 编译管线架构

```mermaid
flowchart TB
    J17["Java 17 面向行为前端（现阶段主推）<br/>@EomBehavior · @EomTrait · 行为原语 · 跨宿主协同块"]
    FUT["独立行为语法前端（远期预留）"]
    RAW["现有手写受管 Mixin（长期并行保留）<br/>@V7Envelope + @EomNode + @Mixin（精细底层补充 & 无损迁移）"]

    IR["统一中间层 EomBehaviorIR（纯 Java 17 · :epiphy-object-model）<br/>类型与目标签名校验 · 多继承 C3 线性化与菱形冲突检查 · 统一元数据与 faultGroup 绑定"]

    B_MIXIN["Mixin Lowering 后端<br/>生成标准 @V7Envelope/@Mixin/@Accessor Java 源码<br/>经 Mixin AP 自动生成 SRG refmap"]
    B_ASM["受管 ASM 字节码后端<br/>编译为紧凑织入指令清单<br/>由 EomMixinPluginBase 执行精细 ASM 织入"]

    RT["统一 EOM 运行期与可视化底座<br/>EomPlanCompiler 五档仲裁 · EomFastGate 整数槽熔断 · ControlBus 撤销 · EomInspectionSnapshot 拓扑图"]

    J17 --> IR
    FUT -. "未来扩展" .-> IR
    IR -- "常规可映射行为" --> B_MIXIN
    IR -- "超越 Mixin 局限的行为" --> B_ASM
    B_MIXIN & B_ASM & RAW --> RT
```

### 3.3 高层面向行为核心能力设计

#### 1. 常用行为原语（抬高 Mixin + ASM 高频模式）
| 行为原语 | 语义意图 | 自动选路后端与降级目标 |
| :--- | :--- | :--- |
| `@OnEnter` / `before` | 方法入口前置介入，可通过返回 `BehaviorFlow.proceed()` 或 `BehaviorFlow.shortCircuit(val)` 决定是否短路，免去手写 `CallbackInfo` | Mixin 后端：`@Inject(HEAD, cancellable)`（或轻量 ASM 入口插桩） |
| `@OnExit` / `after` | 方法正常退出后追加行为，可只读访问返回值与参数 | Mixin 后端：`@Inject(TAIL)` / `@Inject(RETURN)` |
| `@Around` | 环绕改写目标方法，接收强类型 `Proceed<R>` 回调原逻辑，触发熔断或撤销时自动直通原方法 | Mixin 后端：`@WrapMethod` / `@WrapOperation` |
| `@GuardCall` | 条件门控目标方法内某次调用，返回 `boolean` 决定原调用是否跳过 | Mixin 后端：`@WrapWithCondition` |
| `@TransformResult` | 对方法返回值做纯变换或兜底替换 | Mixin 后端：`@ModifyReturnValue` |
| `@HostAccess` | 类型安全读写宿主私有字段或调用私有方法 | 编译期自动生成 `@Accessor` / `@Invoker`（或 ASM 桥接），零运行时反射 |
| `@WeaveState` / `@WeaveContract` | 向目标宿主类静态织入带唯一命名空间的状态字段、接口契约或跨方法联动块 | **受管 ASM 后端**：直接执行安全类结构与字节码织入，不受 Mixin 单类注解限制 |

#### 2. 原生多继承与 Trait 组合（编译期静态展平）
- **行为特质（`@EomTrait`）**：封装可复用的状态字段、前置守卫、故障策略（`faultPolicy` / `faultGroup`）与通用钩子模板（例如 `FaultProtectedRenderTrait`、`WidgetHarvestTrait`、`BusAuditedActionTrait`）；
- **多继承组合**：一个 `@EomBehavior` 可通过 `traits = { TraitA.class, TraitB.class, ... }` 组合多个特质（支持多层继承与菱形继承）；
- **C3 线性化与编译期冲突检查**：
  - 编译器按 C3 算法计算确定的解析顺序；
  - 若两个 Trait 在同一目标点位存在不可自动消解的写冲突，编译期直接报错并要求显式声明 `order` 或覆写消歧；
  - 所有 Trait 字段与辅助方法在编译期静态展平并加唯一前缀，**运行期零多态代理分配、零反射**。

#### 3. 跨宿主类的功能中心化统一管理
- 允许在一个 `@EomBehavior` 单元内声明针对多个宿主类（例如 `Screen`、`GameRenderer`、`KeyboardHandler`）的协同行为，共享同一 `owner`、`programId`、`side`、`faultGroup` 与上下文定义；
- 编译器自动按目标宿主类拆分生成对应的底层织入产物，并在 `EomInspectionSnapshot` 中保留「功能行为单元 ➔ 多宿主目标」的逻辑归属分组，方便在控制台拓扑图中按业务能力整体查看或一键旁路。

#### 4. 可调试性与源码溯源
- 所有由 Mixin Lowering 后端生成的标准 Java 源码输出至 `build/generated/sources/eom/` 并附带清晰源位置注解；
- 所有由受管 ASM 后端生成的字节码变换均带行号与 `EomBehaviorIR` 节点 ID，异常堆栈与 EOM 拓扑检视器均可准确映射回开发者手写的 Java 17 行为源码。

### 3.4 轨道 B 分阶段推进表（Stage E0 — E4）

| 阶段 | 阶段名称 | 核心目标与交付物 | 退出门禁（Exit Criteria） | 状态 |
| :--- | :--- | :--- | :--- | :--- |
| **E0** | **`EomBehaviorIR` 与 C3 多继承展平核** | 在纯 Java 17 `:epiphy-object-model` 内定义 `EomBehaviorIR` 数据模型、语义校验器、C3 多继承线性化器与菱形冲突诊断器（零 MC/Kotlin 依赖）。 | 纯 Java 17 JUnit 测试覆盖多继承、菱形冲突检测、循环依赖拦截、字段命名隔离与 IR 确定性快照。 | `PENDING` |
| **E1** | **Java 17 前端与 Mixin Lowering 后端** | 实现 Java 17 注解前端（`@EomBehavior` / `@EomTrait` / `@OnEnter` / `@OnExit` / `@Around` / `@GuardCall` / `@TransformResult` / `@HostAccess`）与 `MixinLoweringEmitter`（生成标准 `@V7Envelope` + `@Mixin` + `@Accessor` 源码，对接现有 Mixin AP 与 `refmap`）。 | 编译期正确拦截签名不匹配；生成源码零手工修改即可通过 Mixin AP 重映射并接入 `EomFastGate`；与手写受管 Mixin 运行期行为等价。 | `PENDING` |
| **E2** | **受管 ASM 字节码后端与双路统一治理** | 实现 `AsmBehaviorWeaver`（经 `EomMixinPluginBase` 应用，支持 `@WeaveState`、`@WeaveContract`、跨方法编排与精细局部块变换，并自动接入 SRG 映射表）；将两路后端统一纳入 `EomFastGate`、`EomPlanCompiler` 与 `EomInspectionSnapshot`。 | 受管 ASM 织入节点在故障注入时可单点熔断并按 `faultGroup` 联动回退；游戏内 EOM 拓扑图完整呈现 Mixin 路与 ASM 路节点的来源与状态。 | `PENDING` |
| **E3** | **跨宿主统一管理与真实模块实战迁移** | 支持单 `@EomBehavior` 管理多宿主协同钩子；以 2D 全域 GUI 安全接管（Stage G1 的 `Screen` / `PauseScreen` / `GameRenderer` 协同接管）作为首个端到端实战消费方，并验证与现有手写受管 Mixin 共存。 | 2D GUI 接管采用新行为语法实现且通过故障回退、真短路剔除与多 Mod 共存回归；全仓零新增反射。 | `PENDING` |
| **E4** | **开发者文档、诊断增强与远期语法接口预留** | 扩充 `docs/eom-guide-and-examples.md`（补充面向行为写法、Trait 多继承、何时回退手写受管 Mixin 的选型指南）；在控制台拓扑图支持按「行为单元」聚合视图；固化 `EomBehaviorIR` 解析器 SPI 为未来独立语法预留接入点。 | 文档与宪章门禁全绿；全仓 `clean check build` 与 ABI 链接守卫通过。 | `PENDING` |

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
2. **受管 ASM 后端的 SRG 映射依赖**：在 1.20.1 Forge 生产环境中，受管 ASM 后端依赖编译期提取的 Mojmap/SRG 映射元数据定位混淆目标方法与字段；跨 Minecraft 大版本升级时需同步刷新映射表。
3. **独立语法（DSL）暂不立项**：在 Java 17 前端与双路后端经过真实业务验证前，不分散精力维护自定义词法语法与 IDE 插件；独立语法仅保留 `EomBehaviorIR` 层的未来接入契约。
4. **账号认证状态识别的客户端本地边界**：主页面展示的正版 / 离线 / 第三方外置认证标识仅基于客户端本地会话对象与启动参数特征推导，不发起远程验证请求，仅作运行状态提示，不作为服务端鉴权依据。
