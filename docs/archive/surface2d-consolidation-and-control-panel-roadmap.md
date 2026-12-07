# Surface2D 全面原生化并入与游戏内控制面板演进流程规范

> **归档状态 (`ARCHIVED · TAIL_CONSOLIDATED`)**：本文档中 Stage S0–S2、S3 主体与 S3.5 四视图/归源均已完成；经 2026-12-07 代码真相核验，剩余未结项（含原 S3 服务端治理 C2S 协议与非 OP 越权报文无头单测、S1 冲突模式 `nearest/latest/stagger` 补全、`:epiphy-worldops` 控制台注册、`MIG-GUI-004` CoreMod 脚本声明独立呈现、`MIG-GUI-005` Studio 导出验收、独立 `EpiphyStudioScreen` 可视化编辑器与 S5 可见性收紧/实机五元组基线）已全部抽离并整合至 [`docs/next-stage-evolution-roadmap.md`](../next-stage-evolution-roadmap.md) §2.4–§2.5，本文档主体归档留存。  
> **历史文档定位**：定义「平面渲染全量能力并入 `epiphy-surface2d`」与「由 `epiphy-surface2d` 承载的跨组件横向控制面板及高级 V7 调试工作台」的架构边界、前置机制拆解与分阶段实施门禁。  
> **状态**：Stage S0 至 S3 的控制面板 SPI 基座已接入。S3.5 已提供四视图入口，归源与跨模块导出仍在验收。高级 Studio 画布见 S4。
> **关联规范**：[`.agent/rules/epiphy-engineering-charter.md`](../../.agent/rules/epiphy-engineering-charter.md) · [`docs/control-bus-architecture-proposal.md`](../control-bus-architecture-proposal.md) · [`docs/archive/native-mod-migration-plan.md`](native-mod-migration-plan.md) · [`docs/archive/rendering-subsystem-roadmap.md`](rendering-subsystem-roadmap.md)  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

---

## 1. 核心架构决策与职责定位

围绕 `epiphy-bus`（控制总线）已落地的工程现状，确立以下六条核心决策作为后续编码的唯一准绳：

1. **归属与运行模式降级**：
   - 游戏内图形控制面板及其高级调试台**直接由 `epiphy-surface2d` 模块负责实现与渲染**；
   - 当标准受控底座 `core-bus`（`BusOperatingMode.GOVERNED_CORE_BUS`）在场时，开放完整的客户端与服务端受控治理功能；
   - 当极简直通底座 `core-lite`（`BusOperatingMode.PASSTHROUGH_CORE_LITE`，物理不含 `epiphy-bus`）在场时，自动降级隐藏依赖服务端权限阀与受控总线的治理分页，保留本地配置、预设映射、性能遥测、本地沙盒预览与 V7 参数导出；
   - 当 `core-bus` 发生引导握手异常处于 `BusOperatingMode.FAULT_QUARANTINED` 时，严格维持 Fail-Closed 封锁，面板仅以只读模式展示故障诊断摘要与修复指引，拒绝一切状态变更与动态派发。
2. **横向连接件而非模块依赖关系**：
   - 其他组件（如 `epiphy-bus`、`epiphy-fx3d`、后续音频组件或受管扩展模块）可向控制面板提交「可配置项、可调用动作、运行遥测卡片与高级参数 Schema」，但**各组件与 `epiphy-surface2d` 之间严禁产生编译期或字节码层面的相互依赖**；
   - 所有提交均面向 `epiphy-api` 中的纯数据描述符契约（横向注册表 / 总线协同契约）：若未安装 `epiphy-surface2d`，各组件照常运行且回退至 `epiphy-core` 内置的基础 [`EpiphyConfigScreen`](../../epiphy-core/src/main/kotlin/dev/epiphy/client/config/EpiphyConfigScreen.kt) 与 `/epiphy` 指令中心；若未安装某功能组件，面板中不渲染对应分区。
3. **平面渲染能力完整并入 `epiphy-surface2d`（严禁任何 Mod 调用脚本，不为旧组件无限兜底）**：
   - 原过渡脚本承载的 2D 图元树、插值轨道、富文本排版动效、空间目标调度、世界悬浮平面追踪及方块静态绑定能力，全量原生化迁入 `epiphy-surface2d`（划分双端安全包结构），正式注册 `surface2d.hud` 与 `surface2d.block` 原生 V7 能力执行器；
   - **单向纯数据红线**：任何原生模组（含主模块、兼容层与单元测试）严禁读取、依赖或反向调用任何 `.js` 脚本与可执行闭包；旧平面渲染 `.js` 脚本直接进入 EOL 并从 `main` 移除，不为其保留旧网络通道或伪装兼容壳。
4. **主次分层定位（常用控制面板为主，创作调试台为进阶功能）**：
   - **主形态（日常高频控制面板）**：作为使用 Epiphy 组件时的常规交互中枢，打开即呈现清晰直接的日常管控入口；
   - **高级功能（可视化创作与 V7 调试工作台）**：作为面板内的进阶页签/工作模式按需切入，提供屏幕空间鼠标拖拽/旋转摆放、RGB/Alpha 可视化调色、双轨预览广播与标准 V7 参数反向导出，并在契约层为非 2D 能力预留扩展接口。
5. **四大运行期治理支柱规划与当前落地状态**：
   - 规划集成：**① 熔断与异常复位**（已落地）、**② 性能遥测与健康自检面板**（已落地）、**③ 玩家分层权限管理与 `owner` 紧急封禁 UI**（当前通过 `/epiphy auth` 指令中心与服务端权限阀完成，面板交互页签留待后续阶段）、**④ 预设映射（`PresetRegistry`）在线下拉切换**（规划中，当前通过 V7 清单与指令操作）。
6. **严守客户端不可信与外置存储红线**：
   - 客户端 GUI 仅承担「状态快照渲染、客户端本地配置修改、本地沙盒演练」以及「向服务端发送纯数据变更意图」；
   - 一切涉及玩家权限授予/撤销、跨玩家空间广播、服务端能力开关与 `owner` 封禁的请求，必须在服务端经 `NativePermissionValve` 核验真实 `ServerPlayer` 身份与作用域策略，安全文件始终落盘于 `<gameDir>/epiphy-data/`，严禁落入 `saves/<world>/` 或客户端信任缓存。

---

## 2. 前置机制拆解（「底层机制 ➔ 通用能力 ➔ 下游案例」）

遵循工程宪章 §1，在编写任何业务代码前，先将需求还原为四组通用底层机制与明确边界：

```mermaid
flowchart TB
    subgraph API["[1. epiphy-api 薄契约层 · 零 MC/Forge 类依赖]"]
        C_PANEL["横向面板贡献契约<br/>PanelContribution / Setting / Action / Telemetry / StudioSchema"]
        C_EXPORTER["V7 规范化反向导出器<br/>V7CanonicalExporter (默认值差分 + 量纲单位还原)"]
        C_DTO["跨端纯数据协议模型<br/>Surface2D 帧模型 & 总线治理快照/意图 DTO"]
    end

    subgraph CORE["[2. epiphy-core 基础设施层]"]
        NET["epiphy:main 多路复用二进制信道<br/>帧大小硬限 / 协议版本校验 / 端侧分发桥"]
        FALLBACK["EpiphyConfigScreen 基础列表兜底<br/>(当 epiphy-surface2d 未安装时继续生效)"]
    end

    subgraph PRODUCERS["[横向提交方 · 零引用 surface2d]"]
        P_BUS["epiphy-bus (服务端)<br/>提交权限阀快照/变更处理器、owner 与熔断治理项"]
        P_FX3D["epiphy-fx3d<br/>提交 3D 开关、缓存清理动作、未来 Studio 参数 Schema"]
        P_OTHER["后续音频 / 扩展模块<br/>按需注册描述符"]
    end

    subgraph S2D["[epiphy-surface2d · 平面引擎与控制面板宿主 · 零引用 bus/fx3d]"]
        S2D_SRV["服务端编排 (dev.epiphy.surface2d.server)<br/>空间目标解析 / 配额限流 / world_plane 视距追踪 / block 绑定"]
        S2D_CLI["客户端渲染核 (dev.epiphy.surface2d.client)<br/>2D 图元树 / 插值轨道 / FBO 合成 / 文本分桶合批 / V7 执行器"]
        S2D_UI["自绘控制面板与高级工作台 (dev.epiphy.surface2d.client.panel)<br/>日常治理四分区 + 2D 变换手柄 Gizmo + RGB 色盘 + 双轨派发"]
    end

    P_BUS & P_FX3D & P_OTHER -- "仅注册纯数据描述符" --> C_PANEL
    S2D_UI -- "聚合渲染描述符 & 导出 V7" --> C_PANEL & C_EXPORTER
    S2D_SRV & P_BUS <-->|"C2S 意图 / S2C 快照与渲染帧"| NET
    NET <--> S2D_CLI & S2D_UI
```

### 2.1 机制一：零耦合横向面板贡献契约（`epiphy-api.panel`）
- **底层机制**：在 `epiphy-api` 中定义不含任何 `Screen`、`GuiGraphics` 或 `AbstractWidget` 引用的纯声明数据模型与线程安全注册表（[`ControlPanelContracts.kt`](../../epiphy-api/src/main/kotlin/dev/epiphy/api/panel/ControlPanelContracts.kt) / [`ControlPanelRegistry.kt`](../../epiphy-api/src/main/kotlin/dev/epiphy/api/panel/ControlPanelRegistry.kt)）：
  - **已落地基础契约**：`PanelSectionContributor`（配置分区）、`PanelControlItem`（`Toggle` / `Choice` / `RangeNumber` / `ActionTrigger` / `StatBadge`）、`PanelOverviewStat`（概览数字读数）、`PanelDomainStatus`（模块域状态）、`PanelTopologyContributor`（纯数据节点/边/检视器拓扑图源）、`PanelDiagnosticsContributor`（耗时与健康行）与 `PanelOnboardingStep`，每项标注运行模式要求（`ANY` / `REQUIRE_GOVERNED_BUS`）与执行域（`CLIENT_LOCAL` / `SERVER_GOVERNED`）；
  - **后续 Stage S4 预留扩展槽**：`StudioTargetDescriptor`（面向高级创作工作台，声明 V7 能力的参数字段表、物理量纲与可选空间操纵特征 `PLANE_2D_TRANSFORM` / `VIEWPORT_3D_PREVIEW`）。
- **通用能力与已知边界**：
  - 任意模块只需向 `epiphy-api` 注册描述符即可出现在 `epiphy-surface2d` 的控制面板中，满足 `:epiphy-bundle:verifyModularArchitectureAndBundle` 的零横向字节码引用约束；
  - **已知边界**：`epiphy-api` 描述符仅表达结构化控件语义与纯数据载荷，不支持外部模块直接塞入自定义 OpenGL 绘制闭包（确需专用视口的模块通过标准预览特征枚举交由宿主渲染器按契约绘制）。

### 2.2 机制二：双端原生平面渲染管线与 V7 执行器（`epiphy-surface2d`）
- **底层机制**：
  - **公共纯模型（`dev.epiphy.surface2d.common`）**：2D 图元树节点（`rect` 含 5 种 `fill` 策略与 `mask`、`sprite`、`nine_slice`、`item`、`text`、`group`）、插值轨道定义（`lerp`、`trail`、`impulse`）、归一化锚点与紧凑 `FriendlyByteBuf` 编解码器（输入入口单点完成主名 + 至多 2 个官方别名的归一化，内部管线与网络帧零别名）；
  - **服务端调度层（`dev.epiphy.surface2d.server`）**：管理空间范围广播（按维度与半径筛选在线 `ServerPlayer`）、同组冲突淘汰策略、玩家命名空间 `u:<uuid>` 配额限流、`world_plane` 区块视距同步及 `surface2d.block` 方块静态绑定生命周期；**字节码严禁引用任何 `net.minecraft.client.*` 或 `com.mojang.blaze3d.*` 类**；
  - **客户端合成与执行层（`dev.epiphy.surface2d.client`）**：整合活跃面板队列、单调时钟轨道求值（单帧 `dt` 上限钳制 `100 ms`）、HUD 禁区避让与旋转包围盒内缩裁剪、打字机/逐字抖动/淡出状态机，复用已落地的 [`NativeTextBatchEngine`](../../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/text/NativeTextBatchEngine.java)、[`FboCachePool`](../../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/fbo/FboCachePool.java) 与 [`GuiInterceptionHooks`](../../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/hook/GuiInterceptionHooks.java)，并向运行时注册 `surface2d.hud` 与 `surface2d.block` 的 `V7CapabilityExecutor`。
- **通用能力与已知边界**：
  - 消除 Rhino 解释器逐帧桥接与字符串 JSON 组包开销，打通 `V7ProgramManifest` 到原生 2D 渲染的完整闭环；
  - **已知边界**：`glScissor` 硬件裁剪受限于屏幕轴对齐矩形，带旋转角（`tilt != 0`）节点的比例裁剪继续默认采用局部几何/UV 收缩（`clip.mode = "local"`）；开启第三方光影包时，`world_plane` 遵循既有光影兼容策略保护主帧缓冲绑定状态。

### 2.3 机制三：自绘轻量 UI 组件库与「日常面板 + 高级画布」双模式交互
- **底层机制**：
  - 复用 `epiphy-surface2d` 自身的九宫格/矩形填充、裁剪视口与批处理文本渲染，构建一套不依赖外部 GUI 框架的自绘面板组件集（左侧模块/功能导航树、虚拟滚动属性表、搜索过滤框、三态权限作用域开关矩阵、HSV 色相环/明度饱和度拾色板 + Alpha 滑条 + `#RRGGBB` 十六进制双向输入框、屏幕 2D 变换手柄 Gizmo）；
  - **双轨派发状态机**：画布编辑器的内部工作模型直接采用强类型 V7 参数结构——「本地预览轨」直接写入客户端本地沙盒图层（带独立沙盒命名空间前缀，关闭或重置时一键清空，无需服务端权限）；「受控广播轨」将纯数据参数与目标范围封装进 `epiphy:main` C2S 请求，由服务端权限阀按真实调用源与作用域策略（`PUBLIC / CHEATS / AUTHORIZED / ADMIN`）审批、裁剪配额后派发。
- **通用能力与已知边界**：
  - 同一套界面框架在日常模式下承载高频运维与玩家设置，切入高级模式后成为所见即所得的空间排版与样式调参器；
  - **已知边界**：客户端界面看到的权限勾选态与实例列表属于最近一次 S2C 同步快照，多人并发修改时以服务端原子存储的最终裁决回包为准；单包 C2S 提交严格限制字节上限与发送冷却间隔，防止恶意客户端构造超大报文刷屏。

### 2.4 机制四：V7 规范化反向序列化器（`V7CanonicalExporter`）
- **底层机制**：在 `epiphy-api` 中实现与正向解析器对称的无状态导出纯函数：
  - 对照目标能力的标准默认值表执行**差分提取（Delta Extraction）**，默认省略未偏离默认值的冗余字段（亦支持切换“完整显式导出”）；
  - 按当前选定的 [`V7UnitContext`](../../epiphy-api/src/main/kotlin/dev/epiphy/api/v7/V7Units.kt) 将内部归一化值还原为带显式单位的可读字面量（如角度输出 `"15 deg"`、时长输出 `"60 tick"` 或 `"1200 ms"`、颜色输出 `"#FF5555"` 或 `"#CCFF5555"`），支持输出为 **标准 V7 JSON 清单**、**可复用 `define` 预设片段** 或 **KubeJS 调用代码片段**。
- **通用能力与已知边界**：
  - 保证 `导出文本 ➔ V7 正向解析器 ➔ 内存 IR` 往返语义等价（Round-Trip Equivalence）；草稿文件仅按需保存在客户端外置 `<gameDir>/epiphy-data/studio-drafts/` 目录；
  - **已知边界**：反向导出仅针对纯数据声明参数与表达式绑定，无法反向还原外部脚本自定义的动态闭包函数逻辑。

### 2.5 机制五：跨环境纯 Java 17 EOM 注入点检视快照、纯基座 SPI 拓扑接入与终末地 × NASA-Punk 工业视觉
- **底层机制（EOM 跨环境检视模型 `dev.epiphy.objectmodel.inspect` + 纯基座 SPI 隔离）**：
  - 在独立纯 Java 17 前置库 `:epiphy-object-model` 内建立零外部子模块依赖、零游戏类依赖的 `EomInspectionSnapshot` 与 `EomInspectionJsonExporter`，汇总所有已发现的 `@V7Envelope` / `@EomNode` 方法级织入描述符、`EomFastGate` 整数槽编号与实时开闭/异常计数、阶段 A 准入胜负与淘汰原因（`EomRejectionRecord`）、阶段 B Kahn DAG 前驱/后继边、预设与注入点重定向表及冷对象图节点；
  - **`epiphy-surface2d` 严格保持纯通用 GUI 宿主基座**：严禁直接引用 `EomInspectionSnapshot` 或 Sponge `Mixins.getConfigs()`；由 `epiphy-core` 内部的 [`CoreEomPanelContributors`](../../epiphy-core/src/main/kotlin/dev/epiphy/client/config/CoreEomPanelContributors.kt) 与 `epiphy-bus` 内部的 [`BusMixinPanelContributor`](../../epiphy-bus/src/main/kotlin/dev/epiphy/bus/audit/BusMixinPanelContributor.kt) 各自实现 `PanelTopologyContributor` 向 `ControlPanelRegistry` 注册纯数据节点与连线视图，经由宿主 [`TopologyGraphRenderer`](../../epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/client/panel/TopologyGraphRenderer.kt) 渲染，并支持按需一键导出 JSON（落盘至 `<gameDir>/epiphy-data/diagnostics/eom-inspection-snapshot.json`），供未来游戏外 CLI 或 IDE 插件直接复用。
- **终末地工业层次 × 《星空》NASA 朋克视觉、亚像素矢量抗锯齿与交互动效（`dev.epiphy.surface2d.client.panel`）**：
  - 融合终末地精密工业模切层次与《星空》NASA 朋克材质（外层钨钢双层边框与四角扣件、单一深墨 `CONSOLE` 顶栏、右下 `45°` 斜切选中块、冷钛渐变微凹底槽 `#ECEAE2 -> #E0DDD3`、暖白工程纸分层卡片 `#FAF9F5` + 顶白高光倒角 + 底部投影 + 双段 `[━━━━━ ▪]` 顶锚条、低对比度双环旋转天体测绘仪背景弧与游标刻度），**严禁使用终末地高饱和明黄色系（`#FFFA00` / `#FFD800`）**，主强调色收敛为国际宇航橙（`#D65A31`），并按工程宪章 §7.3 允许以克制的低饱和雾钢浅蓝（`#4F7DA8` / `#6798C8`）作为拓扑连线与技术标识辅助点缀；
  - 所有斜切几何块、描边、圆点、工业斜纹与拓扑连线均由纯 Java 17 亚像素羽化矢量渲染器 [`SmoothVectorRenderer`](../../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel/SmoothVectorRenderer.java) 绘制，所有嵌套视口与交互热区均经 [`ScissorStack.pushRect`](../../epiphy-surface2d/src/main/java/dev/epiphy/surface2d/client/panel/ScissorStack.java) 精确裁剪配对；
  - 将 `TrackInterpolator`、`SmoothVectorRenderer` 与 `PoseStack.withPose` 动效绑定在真实交互动作上（界面开合滑入、顶栏斜切块追随、跨页聚焦高亮、按钮悬停/按压形变、分段滑块、拨片开关与拓扑信号脉冲）；
  - **当前底座阶段范围**：已完成控制面板纯基座，并按单一事实源接入 **`Core`、`EOM`、`Bus`、`Surface2D`、`FX3D`、`Audio`** 全量模块的配置分区、自检与跨模块 Studio 导出表单（各模块均经 `EpiphyPanelHostBridge.createBestConfigScreen` 自动升级至控制台）。
- **已知边界**：
  - 类加载期静态 Mixin 字节码织入结构在游戏内仅作只读拓扑检视，运行期仅对已织入的 `EomFastGate` 整数槽提供热开关或故障计数清零，不动态重转换已加载 JVM 类字节码。

---

## 3. 底座三态与组件组合降级矩阵

面板的所有入口与子分页必须严格按运行期探针确定性展示或降级，不在界面上残留点击无效的悬空按钮：

| 环境组合状态 | 日常配置与模块本地开关 | 服务端权限阀 / `owner` 封禁 / 广播审批 | 熔断复位 / 实例清理 / 预设映射 / 遥测 | 高级调试台（Studio 参数导出与本地沙盒） |
| :--- | :--- | :--- | :--- | :--- |
| **`core-bus` + `surface2d`（OP / 获权管理员）** | 完整可用 | 当前经 `/epiphy auth` 指令中心操作；面板内在线授权页签规划中 | 熔断复位、拓扑检视与五元组遥测可用（`PresetRegistry` 下拉切换规划中） | 2D 本地沙盒与跨模块 Studio 四格式导出可用（拖拽画布见 Stage S4） |
| **`core-bus` + `surface2d`（普通未授权玩家）** | 完整可用（仅限本人客户端配置） | **只读提示本机授权摘要**（服务端二次拦截越权包） | **仅限客户端本机域**（查看本机帧耗时与健康状态） | **本地沙盒预览 + V7 导出可用** |
| **`core-lite` + `surface2d`（极简直通底座）** | 完整可用 | **自动折叠隐藏**，顶部状态栏明示当前为 `core-lite` 无权限阀模式 | **可用**（管理本地模块开关、熔断复位、预设重定向与遥测） | **完整可用**（本地预览、V7 导出，单机/直通环境下按无权限阀规则运行） |
| **`FAULT_QUARANTINED` + `surface2d`（握手故障隔离态）** | **锁定只读** | **锁定封禁**（Fail-Closed） | **仅开放只读故障诊断页**（展示握手异常堆栈与审计告警） | **锁定禁用**（禁止任何动态提交） |
| **未安装 `surface2d`（仅 `core-bus` 或 `core-lite`）** | 回退至 `epiphy-core` 原生 [`EpiphyConfigScreen`](../../epiphy-core/src/main/kotlin/dev/epiphy/client/config/EpiphyConfigScreen.kt) | 通过 `/epiphy auth` 指令中心完整操作 | 通过 `/epiphy debug` 指令中心完整操作 | 不可用（按需安装 `epiphy-surface2d` 解锁） |

---

## 4. 分阶段严格演进流程（Stage S0 ～ Stage S5）

每个阶段均须保持仓库可独立编译，并在准出时完整跑通 `./gradlew check build`，严禁跨阶段堆积无法编译的半成品代码。

```mermaid
flowchart LR
    S0["Stage S0<br/>API 横向契约 + V7 反向导出器<br/>+ epiphy:main 帧协议"] --> S1["Stage S1<br/>平面渲染双端内核<br/>全量并入 surface2d"]
    S1 --> S2["Stage S2<br/>V7 执行器 & 特权快道接入<br/>+ 旧平面 JS 脚本退役"]
    S2 --> S3["Stage S3<br/>日常高频控制面板落地<br/>+ 跨模块横向提交接入"]
    S3 --> S4["Stage S4<br/>高级模式：2D 拖拽画布<br/>+ 双轨广播 + V7 导出台"]
    S4 --> S5["Stage S5<br/>跨领域 Schema 扩展验真<br/>+ 可见性收紧与五元组基线"]
```

---

### Stage S0：契约与信道先行（`epiphy-api` 横向契约 + V7 反向导出器 + `epiphy:main` 协议骨架）

- **阶段目标**：在不触碰上层 GUI 渲染细节的前提下，先把零横向耦合的公共契约、V7 往返序列化器与主网络通道编解码防线定死。
- **核心工作项**：
  1. **`epiphy-api` 横向面板贡献模型**：新增 `dev.epiphy.api.panel.*`，定义 `PanelSectionDescriptor`、`PanelControlItem`、`PanelActionRequest`、`PanelGovernanceSnapshot` 与预留的 `StudioTargetDescriptor`，以及无游戏类依赖的 `ControlPanelRegistry`；
  2. **`epiphy-api` V7 规范化反向导出器**：新增 `dev.epiphy.api.v7.V7CanonicalExporter`，实现默认值差分提取、物理量纲字面量还原（`deg / rad / ms / tick / s / block / px@64 / #RRGGBB`）以及标准 V7 JSON 与 KubeJS 片段双格式输出；
  3. **`epiphy-core` `epiphy:main` 多路复用报文分发表**：在 [`EpiphyNetwork`](../../epiphy-core/src/main/kotlin/dev/epiphy/core/network/EpiphyNetwork.kt) 上建立按子通道 ID 分发的二进制帧注册机制（含单包字节上限校验、协议版本头核验、服务端主线程 `enqueueWork` 投递与客户端发包速率节流器），使 `epiphy-bus` 与 `epiphy-surface2d` 可各自向 `epiphy:main` 注册独立业务帧处理器而互不引用。
- **准出验收门禁**：
  - `epiphy-api:test` 新增 `V7CanonicalExporterTest`：断言任意带单位参数经「正向解析 ➔ 反向导出 ➔ 二次正向解析」后 IR 完全一致，且默认值字段按差分规则准确剔除；
  - `epiphy-api` 编译产物经字节码守卫校验，确认零 Minecraft / Forge 类混入、零子模块依赖；
  - 新增核心契约类注释全部包含如实的 `已知边界` 说明，并登记进 `EngineeringCharterGuardTest`。

---

### Stage S1：平面渲染双端内核全面并入 `epiphy-surface2d`

- **阶段目标**：将存量 KubeJS 平面渲染器（客户端）与平面渲染调度器（服务端）的通用机制完整迁入 `epiphy-surface2d`，使 `epiphy-surface2d` 成为真正自包含的双端平面合成模组。
- **核心工作项**：
  1. **双端包结构切分（严守 Dedicated Server 安全）**：
     - `dev.epiphy.surface2d.common.*`：纯数据图元节点模型（`rect / sprite / nine_slice / item / text / group`）、5 种统一 `fill` 描述、插值轨道模型、主名+双官方别名归一化器与 `FriendlyByteBuf` 紧凑编解码器；
     - `dev.epiphy.surface2d.server.*`：服务端调度状态机（`toPlayer / inDimension / deactivate / clear`）、同组冲突策略（`overlap / merge / nearest / latest / stagger`）、玩家命名空间配额隔离、`world_plane` 视距追踪器及 `/epiphy surface2d`（含 `danmaku` 官方别名）子命令定义（通过 `ControlBusSpi` / 软协议注册，不硬引 `dev.epiphy.bus.*`）；
     - `dev.epiphy.surface2d.client.scene.*`：客户端活跃覆盖层生命周期管理、`vars` 队列内原地合并与 `tracks` 单调时钟求值、HUD 禁区自动避让、旋转包围盒防出屏钳制、富文本内联标签解析与打字机/逐字震动/七种淡出状态机，底层直接驱动 `NativeTextBatchEngine`、`FboCachePool` 与 `NativeSurface2DAccelerator`。
  2. **双端入口升级**：更新 [`EpiphySurface2DMod`](../../epiphy-surface2d/src/main/kotlin/dev/epiphy/surface2d/EpiphySurface2DMod.kt) 的 `serverTarget` 与公共初始化逻辑，挂载服务端调度器与网络报文处理器。
- **准出验收门禁**：
  - `Surface2DModuleRegressionTest` 扩展 Dedicated Server 字节码隔离扫描范围，强制覆盖 `dev/epiphy/surface2d/common/**` 与 `dev/epiphy/surface2d/server/**` 全部编译类，断言零 `net/minecraft/client/` 与 `com/mojang/blaze3d/` 引用；
  - 结构不变量单测：校验同一深度阶段跨 $K$ 张字形图集页的合批调用次数上界、队列内同 `slotId` 连续 `patch` 原地合并行为、以及 `proto` 帧越界字段的有限性钳制。

---

### Stage S2：注册 `surface2d` V7 执行器、开通渲染特权快道并退役旧平面渲染脚本

- **阶段目标**：打通控制总线 V7 闭环，接通热路径 `DirectCoreWindow`，并按断代原则清理已原生化的旧 JS 脚本与历史包袱。
- **核心工作项**：
  1. **原生 V7 执行器挂载（已完成）**：在 `epiphy-surface2d` 注册 `Surface2DHudV7Executor`（处理 `surface2d.hud` 的 `open / push / patch / close`）与 `Surface2DBlockV7Executor`（处理 `surface2d.block` 的 `bind / unbind`，订阅 `epiphy-core` 全服唯一 `NativeBlockTrackerService`），支持按 `programId` 与 `owner` 原子撤销；
  2. **`DirectCoreWindow` 热路径实装（已完成）**：`epiphy-surface2d` 向 `ControlBusSpi.requestDirectWindow` 提交带明确 `featureId` 与非空 `reason` 的窗口申请，通过顶层 `inline` `withDirectCore` 读取核心着色器句柄、帧同步时钟并写入五元组遥测采样器，并在触发 `RenderFaultCircuitBreaker` 时通过 `bus.signal (op="trip")` 上报控制总线；
  3. **单向纯数据门面（已完成）**：向桥接中心提供仅接受不可变纯数据 `Map` 与服务端目标实体的 `Surface2DFacade`（`EpiphySurface2D`），严格拒绝任何脚本闭包回调；
  4. **测试脱钩与旧脚本正式 EOL 删除（已完成）**：
     - 已移除 `epiphy-surface2d` 测试配置中的 Rhino 依赖，将 [`Surface2DModuleRegressionTest`](../../epiphy-surface2d/src/test/kotlin/dev/epiphy/surface2d/Surface2DModuleRegressionTest.kt) 升级为纯原生回归测试；
     - 已将仓库内存量演示脚本直接改写对齐 V7 `surface2d.block` 与纯数据接口，并从 `main` 分支正式移除 `Epiphy的-平面渲染器.js` 与 `Epiphy的-平面渲染组件.js`。
- **准出验收门禁**：
  - 控制总线向 `surface2d.hud` 与 `surface2d.block` 提交 V7 清单返回 `AVAILABLE -> PROCEED`，`revokeOwner` 可即时摘除对应常驻面板并使 `DirectCoreWindow` 世代号失效；
  - `BytecodeSafetyGuardTest` 校验 `epiphy-surface2d` 内的 `withDirectCore` 调用点无 `Function1` 闭包分配与基本类型装箱指令；
  - 删除旧 `.js` 平面脚本后，全仓 `./gradlew check build` 与 `EngineeringCharterGuardTest` 全绿通过。

---

### Stage S3：日常高频控制面板（主形态）落地与跨组件横向提交接入

- **阶段目标**：在 `epiphy-surface2d` 客户端落地默认打开的「常用控制面板」，并通过横向契约接入 `epiphy-bus`、`epiphy-core` 与 `epiphy-fx3d` 的治理与配置项。
- **核心工作项**：
  1. **`epiphy-surface2d` 自绘面板容器与基础控件集（`dev.epiphy.surface2d.client.panel`）**：
     - 实现响应式分栏容器、键盘快捷键呼出（默认绑定小键盘 `Num Lock` / `GLFW_KEY_NUM_LOCK`，配合 `KeyConflictContext.IN_GAME` 与 `InputEvent.Key` 直通响应，并兼容模组列表「配置」按钮与 `/epiphy surface2d panel` 指令直达）、关键词过滤框、开关、分段选择与精度滑块；
  2. **四大标准治理分区实现状态**：
     - **分区 A · 模块与功能开关（已落地）**：自动聚合所有已安装模块的 `CLIENT_LOCAL` 与 `SERVER_GOVERNED` 开关及快捷动作（`Core`、`Surface2D`、`FX3D`、`Audio` 均通过 `ControlPanelRegistry` 单一事实源横向注册）；
     - **分区 B · 玩家权限与作用域管理（规划中，现行以 `/epiphy auth` 为准）**：待后续接入服务端治理查询/变更协议，校验真实 `STRICT_OP / ADMIN` 身份后展示在线/历史玩家授权快照、可用作用域树与 `allowNameGrant` 状态；现行版本统一由 `/epiphy auth` 指令中心执行授予（`grant`）、撤销（`revoke`，写入外置 `revocations.json` 墓碑）与口令确认；
     - **分区 C · 熔断复位、EOM / Mixin 拓扑与预设切换（拓扑与熔断复位已落地，`owner` 面板清理与 `PresetRegistry` 下拉规划中）**：展示客户端/服务端熔断器状态、EOM 决策树与 Mixin 宿主共存图（加载期织入结构在游戏内为只读查看，运行期控制已织入 `@EomNode` 开关槽与独立于治理撤销的熔断复位）、外部 Mixin 审计摘要；
     - **分区 D · 性能遥测与健康自检（已落地）**：实时渲染五元组上下文（当前分辨率、`GUI Scale`、ModernUI / 光影状态、活跃实例/字素负载）与各子系统 `Avg / P95 / Max` 耗时指标，以及一键运行健康自检列表与后台异步报告导出。
- **准出验收门禁**：
  - 伪造非 OP 普通玩家身份向服务端发送权限修改、`denyOwner` 或全局开关 C2S 报文的无头安全单测：断言服务端 `NativePermissionValve` 逐一拒绝全部越权测试向量，且外置 JSON 文件字节未发生任何改动；
  - 校验 `core-bus`、`core-lite` 与 `FAULT_QUARANTINED` 三种模式下面板可见分区与只读锁定的状态机单测；
  - `:epiphy-bundle:verifyModularArchitectureAndBundle` 通过，确认 `bus`、`surface2d`、`fx3d` 彼此依旧零字节码交叉引用。

---

### Stage S3.5：EOM / Mixin 四视图、来源追溯与能力导出

本阶段承接 Stage S3 纯基座 SPI 落地，专门解决三类结构性短板：

#### A. EOM / Mixin 四视图分离（视图入口已接入）
- **现状短板**：当前拓扑页将左侧目标列表与右侧单链图固定并排在同一视口中，列表挤占近 30% 横向画布宽度，且缺乏跨目标点、跨模块共享 `FastGate` 槽位与共存宿主类的宏观全局视图。
- **目标交互与视图架构**：
  ```mermaid
  flowchart LR
      subgraph BAR["顶部工作区工具栏 & 导航面包屑"]
          SRC["数据源切换<br/>EOM 受管注入 | Mixin 宿主共存 | 按 Mod 足迹"]
          VIEW["视图模式切换<br/>[清单列表]  |  [拓扑图: 整体结构 / 单点聚焦链]"]
          BREAD["历史导航栈<br/>[← 返回] 整体结构 ▸ 目标类 ▸ 来源 Mod"]
      end

      LIST["① 清单列表视图 (全宽表格)<br/>按目标点 / 来源 Mod / 槽位 / 故障态筛选排序<br/>行内直显来源 Mod 标签 + FastGate 快捷开关<br/>每行提供 [查看单链 ▸] 与 [查看此 Mod ▸]"]
      GLOBAL["②-A 拓扑图 · 整体结构全景 (全宽可平移/缩放画布)<br/>宏观看清：来源 Mod ➔ 宿主目标类/注入点簇 ➔ 共享 FastGate 槽<br/>支持按 Mod / 异常态高亮过滤<br/>点击任意目标点或 Mod 一键下钻"]
      CHAIN["②-B 拓扑图 · 单点聚焦链 (全宽四列原理图)<br/>全宽展示：宿主锚点 ➔ 阶段 A 准入/淘汰 ➔ 阶段 B 织入节点 ➔ FastGate 槽/联动组<br/>任意卡片支持枢轴交叉跳转（穿透同宿主外部 Mixin / 来源 Mod 足迹 / 联动槽位）"]
      MODFP["③ 来源 Mod 改动足迹视图 (Mod Footprint)<br/>集中列出单个 Mod（含未走 EOM 的外部 Mixin）的全部改动：<br/>物理 .jar 来源 + Mixin 配置 + 目标类清单 + 共存冲突标记"]

      LIST -- "点击 [查看单链 ▸]" --> CHAIN
      GLOBAL -- "点击目标点下钻" --> CHAIN
      GLOBAL -- "点击 Mod 节点" --> MODFP
      CHAIN -- "点击织入节点 [查看此 Mod 全部改动]" --> MODFP
      CHAIN -- "点击宿主注入点 [同宿主外部 Mixin]" --> GLOBAL
      MODFP -- "点击某条改动记录" --> CHAIN
  ```

#### B. 外部 Mixin 来源 Mod 归源与四维枢轴交叉追溯（覆盖验收中）
- **现状反直觉痛点**：目前仅支持单向「按目标点 ➔ 看谁改了它」，画布上各节点属于交互死胡同——点击「宿主注入点」无法穿透查看同宿主类的外部 Mixin 共存；点击「阶段 B 织入节点」无法跳转到「这个 Mod 到底一共改了游戏里哪些地方」；点击「联动 N 处钩子」无法查看共用同一门禁槽的全部受影响点位。
- **未走 EOM 的外部 Mixin 来源 Mod 反查机制（落于 `epiphy-bus`，零非法反射）**：
  1. **主归源路径（已落地）**：结合 `Mixins.getConfigs()` 与 `ModList.get().modFiles`，通过 `Files.exists(modFile.findResource(configName))`、JAR `META-INF/MANIFEST.MF` 的 `MixinConfigs` 声明以及按长度降序的包段边界兜底，映射出每个外部 Mixin 所属的 **`modId`、模组显示名、版本号与 `.jar` 文件名**；
  2. **动态配置增强兜底（已落地）**：对动态 `Mixins.addConfiguration(...)` 配置，按 `imCfg.mixinPackage` 匹配 `IModFile.scanResult` 真实 Java 包前缀索引及 `imCfg.plugin` 类的 `CodeSource` 物理 JAR 路径；
  3. **检视证据边界**：使用 Mixin 配置和当前可见的 Mixin 元数据查询宿主。CoreMod 脚本声明需要独立的展示和取证方式，类加载仍由宿主控制。
- **四维实体枢轴交叉跳转（Pivot Navigation）**：
  - 将排查域抽象为四类可互相跳转的一等实体：**`来源 Mod (modId/.jar)` ◀──▶ `宿主目标类 / 注入点` ◀──▶ `织入节点 / Mixin 方法` ◀──▶ `共享 FastGate 槽位 / 熔断组`**；
  - 任意视图中选中上述任一节点，检视栏与双击动作均提供语境化直达跳转：
    1. 点击 **织入节点 / 外部 Mixin** ➔ 一键进入 **「该 Mod 改动足迹（Mod Footprint）」**，完整查看此 Mod 修改了哪些目标类、哪些受 EOM 管控、哪些与 Epiphy 或第三方存在同目标类共存；
    2. 点击 **宿主注入点** ➔ 一键穿透查看 **同宿主类的全部外部 Mixin 共存关系**（反之亦可从 Mixin 共存图穿透回 EOM 单点链）；
    3. 点击 **联动 N 处钩子（共享槽位/熔断组）** ➔ 直接展开该槽位影响的全部点位列表，辅助评估旁路/复位的爆炸半径；
  - 顶栏维护轻量 **IDE 式导航历史栈与面包屑（`[← 返回]`）**，跨维度跳转后可一步步原路退回，不丢失上下文。
- **纯基座契约演进（零反向耦合）**：
  1. 在 `:epiphy-api` 的 `ControlPanelContracts.kt` 中新增 `PanelTopologyViewMode { LIST_LEDGER, GLOBAL_GRAPH, FOCUSED_CHAIN, MOD_FOOTPRINT }` 与抽象枢轴跳转描述符 `PanelTopologyPivotLink(targetProviderId, targetViewMode, targetEntityId, labelKey)`；
  2. `PanelTopologyContributor` 保留向后兼容并扩展 `buildGlobalGraphView(...)`、`buildFocusedChainView(...)` 与 `buildModFootprintView(modId, ...)`，节点可携带 `pivotLinks: List<PanelTopologyPivotLink>`；
  3. `TopologyGraphRenderer` 提供 `GraphCamera2D(panX, panY, zoom)`（在 `GLOBAL_GRAPH`、`MOD_FOOTPRINT` 及多节点 `FOCUSED_CHAIN` 均支持拖拽平移、滚轮缩放 `min(0.30x, fitZoom) .. 2.60x`、`Fit` 复位、窗口缩放重适配、单节点拖拽、右键隐藏与全视图「恢复隐藏」及悬停链路高亮），并与纯 Java 17 `EomInspectionSnapshot` 导出结构保持同构，方便未来游戏外 / IDE 工具直接消费同一份 JSON 渲染全部视图。

#### C. 全模块能力覆盖面与声明式导出

**验收状态** `IN_PROGRESS`

Studio 已注册方块绑定、世界特效、点实例预设和音频播放表单。方块目标、标题、特效色值及音源可编辑。HUD、物品特效、对象模型和治理配置仍需接入，各格式需按实际消费者验收。

**验收条件**

- [ ] 模块能力：方块绑定、HUD 图元树和轨道、物品与世界特效、点实例预设、音频声场及对象模型覆盖公开操作和必要输入。
- [ ] 音频资产：注册音源、本地 `file:` 和服务端 `server:` 可选择并往返保留，服务端 MP3 场景验证资产下放、客户端解码和播放。
- [ ] 导出消费者：V7 清单、`define` 预设、扁平指令和 KubeJS 片段经对应入口校验，变更非默认参数后保留操作和参数语义。
- [ ] 模块与权限：分别验证可选模块缺席、两类底座和故障隔离，受控操作沿用现行权限入口。
- **现状短板**：当前控制面板调试台内的「导出」与实时预览功能仅覆盖极少数 2D HUD 预设参数（标牌样式、缩放、倾角、震动模式），而各原生模块已实际具备的大批底层能力在 GUI 中处于未启用/被闲置状态，包括：
  - **`epiphy-surface2d`**：完整 2D 图元树（`rect` 5 种渐变/着色器填充与 `mask`、`sprite`、`nine_slice`、`item`、`text`、`group`）、插值轨道（`lerp` / `trail` / `impulse`）、7 种淡出样式、方块静态绑定 `surface2d.block` 与世界悬浮平面 `world_plane`；
  - **`epiphy-fx3d`**：物品自定义 GLSL 着色器覆层与三维环绕几何（`fx3d.item`）、世界空间 3D 光环/光柱/螺旋/球壳/冲击波/多边形星弦环/点云簇（`fx3d.world` / `fx3d.point_instance`）；
  - **`epiphy-audio`**：3D 空间声场、自定义衰减曲线（`linear / smooth / cutoff / flat`）、多格式 `file:` / `server:` 音源、热更新与原版 BGM 避让（`audio.field`）；
  - **`epiphy-core` / `epiphy-bus`**：`object_model@1` 声明式组合规则、`PresetRegistry` 预设重定向与权限作用域配置导出。
- **后续演进方向**：
  - 严禁在 `epiphy-surface2d` 中为其他模块硬编码导出表单；由 `:epiphy-api` 落地声明式能力描述符 `StudioTargetDescriptor` 与统一 `V7CanonicalExporter` 扩展；
  - 各功能模块在自身内部声明其全部原生 V7 能力的参数 Schema、物理量纲、默认值表与预览特征，面板基座自动生成对应参数编排器，并支持一键导出为**标准 V7 JSON 清单**、**可复用 `define` 预设**、**`/epiphy ...` 扁平指令**与 **KubeJS 调用片段**，让已开发的原生模块能力在控制面板中得到充分释放。

---

### Stage S4：高级模式 —— 2D 可视化操纵画布、双轨广播与 V7 调试导出台

- **阶段目标**：在控制面板内解锁进阶「创作与调试工作台（Studio）」视图，完成屏幕直接拖拽/旋转放置、可视化调色、双轨受控派发与标准 V7 反向导出闭环。
- **核心工作项**：
  1. **直接操纵画布（Direct Manipulation Overlay）**：
     - 开启画布聚焦态时可半透明收起侧边栏，直接在真实游戏 HUD 背景上操作目标元素：提供鼠标拖拽平移 `(rx, ry)`、9 宫格与命名 HUD 锚点磁吸、外圈旋转手柄调 `tilt`、角点拖拽调 `size`，实时绘制旋转包围盒与 HUD 避让参考框；
  2. **HSV/RGB 可视化颜色表与量纲属性检查器**：
     - 提供色相/饱和度/明度色盘、Alpha 透明度条、近期取色板与 `#RRGGBB / #AARRGGBB` 输入框（可一键切换编辑主文本色、副标题色、描边/发光色或矩形渐变色标）；
     - 动态挂载 `surface2d.hud` 的排版、打字机、震动（含逐字抖动周期与幅度）、淡出样式与生命周期选项控件；
  3. **双轨触发（「仅自己可见」vs「受控范围生成」）**：
     - **本地预览模式**：参数改动即时驱动本机沙盒图层，支持重播入场/淡出动画，无需任何管理员或作弊权限；
     - **场景派发模式**：配置目标选择器（仅自己 / 周围半径 $R$ 方块内玩家 / 当前维度）并提交服务端；服务端按权限阀策略裁决——具备管理员或 `surface2d.broadcast` 授权时直接向目标玩家屏幕下发，普通玩家则按服务端当前预设策略（如允许受限自用或驳回广播）执行；
  4. **一键导出标准 V7 与本地外置草稿箱（剪贴板四格式导出已落地，磁盘草稿箱为 Stage S4 待实现项）**：
     - 当前版本支持实时编辑内存草稿并通过 `V7CanonicalExporter` 一键复制到系统剪贴板（不支持的格式自动置灰禁用）；Stage S4 将进一步支持从剪贴板反向载入画布，并将草稿持久化至 `<gameDir>/epiphy-data/studio-drafts/*.json`（调用 `EpiphyDataManager.isPathInsideWorldSave` 守卫确保存储位于存档外部）。
- **准出验收门禁**：
  - 画布坐标正逆投影单测：在不同窗口宽高与 `GUI Scale` 下，验证鼠标屏幕坐标 ➔ 归一化 `(rx, ry)` / 旋转角 `deg` ➔ `V7CanonicalExporter` 导出文本 ➔ 重新解析回画布的数值精度与量纲一致性；
  - 服务端广播权限与配额限流单测：验证未授权玩家请求大半径周围广播时被服务端拦截，获权玩家或合规预设请求按半径准确筛选目标并受 `u:<uuid>` 同屏条数上限约束；
  - 外置草稿存储路径安全单测：验证草稿读写拒绝任何位于 `saves/<world>/` 内的路径。

---

### Stage S5：跨领域扩展接口验真、可见性收紧与实机五元组基线归档

- **阶段目标**：验证控制面板与高级调试台的预留接口对其他非 2D 组件真正通用，并完成模块内部封装收口。
- **核心工作项**：
  1. **非 2D 组件横向接入验真**：在 `epiphy-fx3d` 中仅引用 `epiphy-api` 的 `StudioTargetDescriptor`，注册一份 `fx3d.item` 参数检视与颜色/速率调参 Schema，在不修改 `epiphy-surface2d` 核心画布代码的前提下，验证面板可自动渲染其属性检查器并导出标准 `fx3d.item` V7 片段（为后续空间特效 `fx3d.world` 与空间音频 `audio.field` 铺平标准范式）；
  2. **内部可见性收敛**：将 `epiphy-surface2d` 内部的批处理队列、FBO 合成状态机与面板内部渲染辅助类收敛为 Kotlin `internal` 或包级私有，仅保留 `epiphy-api` 契约注册、V7 执行器与受控入口；
  3. **文档与实机测量五元组同步**：按工程宪章 §3 记录面板常驻关闭态、日常面板打开态与高负载 2D 画布预览态在明确五元组环境（计时边界、分辨率与 `GUI Scale`、原版/ModernUI/Iris 管线栈、并发实例与字符负载、连续 $\ge 300$ 帧 `Avg / P95 / P99 / Max`）下的实测基线，同步更新主 `README.md` / `README_EN.md` 与架构状态表。
- **准出验收门禁**：
  - 全仓 8 子模块 `./gradlew check build`（含 `EngineeringCharterGuardTest`、`BytecodeSafetyGuardTest`、`ControlBusGovernanceAndValveTest`、`Surface2DModuleRegressionTest`、`Fx3DModuleRegressionTest`、`AudioSubsystemAndBytecodeTest` 及 `verifyModularArchitectureAndBundle`）全部通过。

---

## 5. 全流程硬性约束核查表（每阶段合并前必检）

1. **零横向硬耦合检查**：`epiphy-surface2d` 是否误引用了 `dev.epiphy.bus.*`、`dev.epiphy.fx3d.*` 或 `dev.epiphy.audio.*`？`epiphy-bus`、`epiphy-fx3d` 或 `epiphy-audio` 是否误引用了 `dev.epiphy.surface2d.*`？
2. **专用服务端（Dedicated Server）安全检查**：`epiphy-surface2d` 的模组入口、配置类、`common` 包与 `server` 包是否在方法签名、字段或内联闭包中混入了任何客户端专属类？
3. **客户端不可信检查**：服务端 C2S 报文处理器是否对每一笔权限变更、能力挂起、`owner` 封禁与跨玩家广播都重新执行了服务端 `NativePermissionValve` 真实调用源鉴权与参数有限性钳制？
4. **外置存储红线检查**：新增的客户端草稿或服务端配置是否全部位于 `<gameDir>/epiphy-data/` 或 `<gameDir>/config/` 下，且绝不触碰 `saves/<world>/`？
5. **Mixin 与 EOM 兜底检查**：若阶段实施中确需新增客户端交互钩子，是否已优先评估 Forge 原生事件（`ScreenEvent`、`RenderGuiOverlayEvent`）？确需在 `epiphy-surface2d` 新增 Mixin 时，是否已用 `@V7Envelope` + 方法级 `@EomNode` 包裹且未使用 `@Overwrite` / `@Redirect`？
6. **宪章文风与零案例倒灌检查**：新增代码、注释与文档是否已如实写明 `已知边界`，且未混入任何下游测试案例标识、具象器械词汇、主观自夸措辞或无五元组上下文的裸耗时数字？
