# Epiphy 工程宪章与强制研发流程 (Engineering Charter)

> **适用范围**：本规则对接入本仓库的任何 AI 协作者与人类开发者强制生效，其中可自动判定的部分由 `./gradlew check` 中的 `EngineeringCharterGuardTest` 等检查覆盖。<br>
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。

**速查目录**：[§1 先拆机制再动代码](#1-强制前置拆解流程底层机制--通用能力--下游案例) · [§2 平实注释](#2-默认不完美原则与平实自然的注释规范) · [§3 性能测量](#3-性能指标与实机测量五元组协议) · [§4 版本、V7 真值源、数据红线与分模块本地化](#4-版本v7-真值源数据红线与分模块本地化) · [§5 语言分工与 Mixin 选型](#5-kotlin--java-语言分工与-mixin-选型原则) · [§6 断代与去脚本化](#6-破坏性改动断代与原生去脚本化原则) · [§7 GUI 面板禁令](#7-gui-控制面板与可视化平台禁令) · [§8 提交前自检](#8-提交前自检清单) · [§9 验证与重复漏检](#9-缺陷驱动的验证优先原则)

---

## 1. 强制前置拆解流程：「底层机制 ➔ 通用能力 ➔ 下游案例」

同一原则适用于代码、文档、设计和协作流程。先从使用者的任务确定改进目标、应保留的能力和授权边界，再查明哪个决策或机制导致偏差。修改应落在有证据支持的责任层。用原问题验证修复，用应保持不变的场景检查副作用。更新规则本身也遵循此流程，AI **每次修改仓库文件并完成验证后**（以及每次提交前）都必须在 Git 私有目录的 `epiphy-audit/` 按固定格式留档，写明明确身份（`宿主 / 模型标识`）、职责、变更、删除、文档影响、未完成项与验证结果，并用 `tools/EpiphyCommitGate.java verify --worktree` 核验。共享审计报告按实际日期建档为 `docs/audit-YYYY-MM-DD.md` 并汇总于 [`docs/audits.md`](../../docs/audits.md)，不得写死特定历史日期。具体做法见 [工程决策与验收 Skill](../../.agents/skills/epiphy-engineering/SKILL.md)。

**新增职责前先判断产品边界。** 按[开发原则](../../docs/engineering-lifecycle-proposal.md#产品边界与开发过程)说明用户任务、归属、已有支撑与新增维护成本。超出定位的需求归独立产品，不得借可选模块、通用接口或低实现成本并入。探索脚本可在生产路径外验证假设，保留复验依据即可。下述机制拆解不要求把局部需求上移。

在修复任何缺陷、优化性能或新增功能前，**严禁直接针对具体报错表象、某张截图或某件测试道具去修补通用层**。本条所称「通用层」包括：`epiphy-api`、`epiphy-object-model`、`epiphy-core`、`epiphy-bus`、`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio`、`epiphy-worldops`，以及 `kubejs/*/通用组件/`。

动笔修改代码前，必须按以下四步完成问题降维：

```mermaid
flowchart LR
    S["① 表层现象<br/>在哪个场景看到了什么"] --> M["② 底层机制归因<br/>还原为管线/时序/状态机/线程/I/O 问题<br/>（禁止出现具体道具或玩法词汇）"]
    M --> C["③ 通用能力契约与已知边界<br/>参数化原语 + 前置条件 + 退化边界"]
    C --> D["④ 下游案例消费<br/>仅在案例层通过公开配置调用"]
    D -. "案例暴露新缺口时，回到 ②" .-> M
```

1. **表层现象（Symptom）**：记录在哪个具体测试场景观察到了什么现象（例如某件测试物品的光环被贴图遮挡、某段富文本帧率下降）。
2. **底层机制归因（Mechanism — 禁止出现任何具体道具/玩法词汇）**：将问题还原为通用图形管线、缓冲提交时序、状态机转换、线程可见性或存储 I/O 机制（例如 `MultiBufferSource` 延迟固定缓冲与流式自定义 `RenderType` 的提交顺序未隔离）。
3. **通用能力契约与已知边界（Capability & Boundaries）**：核心层应提供什么参数化原语或状态契约？成立的前置条件是什么（如调用线程、OpenGL 状态假设）？在什么边界下不适用或会退化？
4. **下游案例消费（Downstream Case）**：仅在案例层（如 `kubejs/*/小玩意与案例/` 或独立演示包）通过公开配置调用该能力；通用层源码、默认值、API 命名与注释对下游案例保持完全无感知。

**机器门禁**：`EngineeringCharterGuardTest` 会自动扫描案例目录中注册的物品 ID、预设 ID、着色器名与贴图标识，连同具象器械部位词表（如剑、刀、刃、护手等），反向检查上述通用层；一旦出现案例概念倒灌，构建直接失败。

### 1.1 能力与预设的边界（结果归预设，机制归能力）
- 具体视觉或玩法结果（例如“三正交面片星芒/光点”）应当作为**某项底层通用能力的预设参数（Preset / Configuration）**提供，而不应作为能力主体本身来命名和设计模块（例如底层能力是“锚点几何实例化”，三正交面片星芒只是其中的一种形态预设）。
- 在追求更高语义密度与通用性的同时，严控抽象层级，避免过度抽象导致概念晦涩或调用成本升高；设计应保持直白可读、职责清晰。

### 1.2 单职责归属与防碎片化铁律（自动化门禁强制审查，不允许跳过）
- **一个模块绝不承担不属于它的职责**：`epiphy-core` 仅承载跨模块公共底座（存储、日志、多路网络、着色器注册、全服唯一 `NativeBlockTrackerService`、子指令与交互式 Help/补全骨架、通用显式资产分片下放底座）；`epiphy-api` 承载纯 Java 17 通用契约、V7 量纲与扁平词条词法底座；音频域（`epiphy-audio`）、2D 平面（`epiphy-surface2d`）、3D 特效（`epiphy-fx3d`）、纯服务端空间批处理（`epiphy-worldops`）、控制总线（`epiphy-bus`）各自独立归属且保持零横向引用。
- **理应由基座承载的能力严禁在功能模块独立造轮子**：
  - 物理方块追踪与区块段扫描 ➔ 统一由 `epiphy-core` 的 `NativeBlockTrackerService` 承担，功能模块严禁直接调用 `NativeSectionScanner`；
  - 网络通信信道 ➔ 统一复用 `epiphy-core` 的 `EpiphyNetwork` 多路子通道，功能模块严禁私建 `SimpleChannel`；
  - `/epiphy` 根指令、权限核验与交互式 `help` ➔ 统一经 `EpiphySubcommandRegistry` / `NativePermissionValve` 挂载，功能模块严禁绕过注册表或使用原生 `CommandSourceStack.hasPermission`；
  - V7 扁平命令词法解析与 Schema 驱动补全 ➔ 统一复用 `epiphy-api` 的 `V7FlatSpecParser` 与 `epiphy-core` 补全骨架，功能模块严禁各自手写独立的 `key=value` 正则分词器；
  - 服务端 ➔ 客户端大资产显式分片下放 ➔ 统一复用 `epiphy-core` 的 `EpiphyAssetDistributionService`，功能模块严禁私建独立分片传输协议。
  - 上述归属红线由 `ModuleOwnershipAndBusGuardTest`、`BytecodeSafetyGuardTest` 与 `epiphy-bundle` 字节码门禁联合执行强制自动化审查，不允许跳过。
- **防止语言混写回潮**：单个生产 `.kt` 文件内 `@JvmStatic` 超过 6 个时由门禁自动拦截，促使其收敛为纯 Java 17 静态工具类。

### 1.3 基础模块热路径性能与慎用反射铁律（自动化字节码门禁守护）
1. **基础热路径性能优先**：基础模块（`epiphy-api`、`epiphy-object-model`、`epiphy-core`、`epiphy-bus`）处于每帧、每 tick、每次方块更新或每次网络帧的高频热路径（如 `EomFastGate.isSlotActive`、`BlockChangeHook`、`NativeSectionScanner` 预编译重载、`DirectCoreWindow`、`EpiphyNetwork`、`TrackInterpolator`）须遵循：
   - 读多写少表优先采用 `volatile` 不可变快照或原始类型数组，写入端低频重建替换；
   - 热路径严禁重复构造注册表查询表、重复解析 `ResourceLocation` / 正则、拼接字符串热键或触发原始类型装箱；
   - 关键热路径的结构不变量由 `BytecodeSafetyGuardTest` 自动验证。
2. **慎用反射与同性质动态查找机制（四级替代阶梯）**：反射（`java.lang.reflect.*`）、`Class.forName`、动态代理（`Proxy`）及 `MethodHandles` 会阻碍 JIT 内联、破坏 JPMS 强封装并使编译期与 ABI 链接守卫失明，非绝对必要不得使用，必须按以下优先级替代：
   - **① 编译期接口 + `ServiceLoader` SPI / 注册表**：自有模块与 `src/compat` 软兼容入口一律走接口发现，禁用 `Class.forName` + `getMethod().invoke()`；
   - **② 编译期 Mixin `@Accessor` / `@Invoker`**：访问原版或 Forge 私有成员时一律使用编译期访问器，严禁 `getDeclaredField` / `setAccessible(true)`；
   - **③ 离线字节码分析（ASM / `ClassReader`）**：跨 Mod 审计与元数据检视直接读 `.class` 字节流，不加载类也不走反射；
   - **④ 显式冷路径白名单兜底**：仅在极少数无法于编译期定型的冷路径（如跨版本第三方公开签名重载、类加载极早期无 `ModList` 探针、运行期安全自检）允许使用，且**必须登记进 `BytecodeSafetyGuardTest` 白名单**，全仓生产代码禁止出现 `setAccessible(true)` 与 `Proxy.newProxyInstance`。

---

### 能力自洽与组件联动

在已声明的公共运行条件下，每个组件必须独立兑现自身业务能力。显式选择 A 与 B 组合出的新能力必须由双方完整提供。若兑现该能力还需要 C，必须在组合时显式选择 C。禁止隐式或传递引入必需能力。

上述选择约束仅适用于能力本身。组件可以直接使用其他组件提供的能力实现联动，无须为这种用法追加组合选择。按[组合验收](../../docs/verification-first.md#组件组合验收)检查撤去联动后的结果。只消失相应的使用方式属于正常行为。若原任务无法完成、结果缺失或必须依赖联动方才能获取，则存在隐式依赖。判定依据是原先承诺的任务，不能临时缩减契约或仅凭调用关系裁决。

### Bus 只能仲裁，不得接管业务编排

Bus 可以依照通用契约执行准入、限额、隔离、路由、事件分发及自身治理状态转换。业务步骤、先后依赖、结果分支、重试与补偿策略由发起方、预设或所属模块定义。不得通过监听器、配置表、回调或通用接口把这些决策移入 Bus。

变更跨模块流程时，指出谁决定下一步。核对[相同治理条件下的两条不同业务路径](../../docs/design-philosophy.md#bus-的仲裁边界)。仅改变业务意图时，Bus 的裁决规则应可保持不变。审查应追踪决策来源，不能仅凭依赖方向、调用次数或是否存在调度方法判定越界。

## 2. 默认不完美原则与平实自然的注释规范

必须默认自己编写的代码**存在未覆盖的边界或潜在缺陷**。代码注释与工程文档的目标是帮助阅读者准确理解**代码做了什么、为什么这么做、在什么条件下会失效**，绝不是向阅读者“推销”代码有多好。

### 2.1 写作要求（自然语言 + 诚实边界）
- **保持流畅自然的陈述句**：用平实、好读的自然语言解释设计意图、协作关系和关键步骤，让接手者顺畅读懂来龙去脉，不要写成生硬的口号或堆砌修辞，也不要机械照抄构建生成器的模板注释。
- **如实交代已知边界与折中**：核心与各子模块的关键类注释应自然说明其前置条件与当前已知限制（例如：“仅限客户端渲染线程调用”、“分桶按 32px 对齐会产生少量边缘显存留白”、“若外部提前中断渲染流需依赖下一次界面切换清理”），并包含 `已知边界` 或 `Limitations` 字样（由门禁检查）。
- **尚未实现的不写成已实现**：尚未落地的保护能力或尚未挂接的执行器，绝不可在注释、模块描述符或文档中提前宣称已经具备；进度状态须与代码一致。
- **按用户入口验收交付**：完成范围覆盖承诺的能力、关键操作和可配置输入。面板注册、按钮回调和示例常量只表示入口存在。导出应交给现行消费者校验，并检查改动后的输入确实保留；修复应覆盖触发缺陷的条件和正常路径（含负向状态转移与真实生产执行器路径，禁止仅用绕过生产入口的合成调用代替端到端验证）。适合自动验证的行为随改动提供回归断言，实机条件按 §3 留档。
- **反面案例持续归档原则**：凡在开发、审计或复核中暴露出的工程反面案例（如测试绕过生产路径、底层能力未接通真实 GUI 入口、布尔重言式或负向状态机失效、会话状态粒度错配、流程约束未转化为自动化门禁等），必须连同「当时漏掉的判断」与「复核时如何发现」记录至 [`.agents/skills/epiphy-engineering/references/counterexamples.md`](../../.agents/skills/epiphy-engineering/references/counterexamples.md)，并同步补齐可稳定观测的门禁检查，避免同类缺陷重复发生。
- **提交前文档完整性与预提交审计硬拦截原则**：执行 `git commit` 前必须由 `.githooks/pre-commit`（调用 `tools/EpiphyCommitGate.java`）执行强制核验；凡公开指令/配置/V7 能力/面板参数变更未同步写清文档、中英文 `README.md` 与 `README_EN.md` 未同步更新、暂存 Markdown 存在失效相对链接/未闭合代码块/未完成占位符（如 `TODO`、`TBD`、`待补`），或缺少与当前 `(HEAD, 暂存树)` 精确匹配的 `.git/epiphy-audit/` 预提交审计记录时，提交必须被直接拦截阻断。

### 2.2 严禁出现的说服性与绝对化措辞
<!-- charter-banned-examples-start -->
以下类型的自夸、营销修辞或绝对化承诺在源码注释与主干技术文档中一律禁止（由 `EngineeringCharterGuardTest` 自动扫描拦截）：
- 主观吹捧与情绪化修饰：`铁桶`、`无懈可击`、`完美`、`极速`、`极致`、`黑科技`、`丝滑`、`连根拔除`、`bulletproof`、`flawless`、`blazingly fast`；
- 掩盖边界的绝对化断言：`绝对恢复`、`绝对安全`、`彻底根治`、`彻底消除`、`彻底告别`、`零损耗`、`零开销`、`永不`、`100% 安全 / 100% 零泄漏 / 100% 兼容`、`zero-overhead`。
<!-- charter-banned-examples-end -->

---

## 3. 性能指标与实机测量五元组协议

没有绑定测量方法与环境条件的毫秒/纳秒数字只是主观声明，不具备工程参考价值。

1. **禁止书写无测量上下文的裸耗时承诺**：
   <!-- charter-banned-examples-start -->
   禁止在源码注释或里程碑验收条件中直接写 `< 0.08 ms`、`<= 0.4 ms`、`< 1ns` 等缺乏测试协议支撑的数字断言。
   <!-- charter-banned-examples-end -->
2. **CI 自动化门禁优先验证「确定性结构不变量」**：
   在 `./gradlew check` 中，用与硬件配置无关的结构指标作为验收标准——例如同一深度阶段内跨 $K$ 张纹理图集页时 `MultiBufferSource.getBuffer` 的调用次数上界、单次场景跨界调用次数、热路径方法字节码不含基本类型装箱指令、是否误刷外层共享缓冲等。
3. **实机耗时报告必须附带「测量五元组」**：

   | 要素 | 必须注明的内容 |
   | :--- | :--- |
   | **计时边界** | 渲染线程 CPU 提交段（`System.nanoTime()` 包裹顶点计算与缓冲写入，不含 GPU 异步光栅化），或 OpenGL `GL_TIME_ELAPSED` GPU 查询 |
   | **分辨率与缩放** | 窗口像素宽高与 `GUI Scale`（如 `1920x1080 @ GUI Scale 2` vs `3840x2160 @ GUI Scale 4`） |
   | **管线栈环境** | 纯原版 `BufferBuilder` / 是否安装 `ModernUI`（是否开启 SDF）/ 是否安装 `Iris` 及具体光影包（开启光影后顶点格式与缓冲刷写路径不同） |
   | **负载规模** | 并发活跃实例数、可见字符/顶点数、描边采样档位 |
   | **统计分布** | 连续采样不少于 300 帧后的 `Avg / P95 / P99 / Max` |

---

## 4. 版本、V7 真值源、数据红线与分模块本地化

1. **版本与协议单一真值源（SSOT）**：
   - 原生模组版本号以 [`gradle.properties`](../../gradle.properties) 中的 `mod_version` 为唯一真值源，禁止在业务代码中重复硬编码失步字符串；
   - 声明式协议、能力矩阵与物理量纲契约统一以 `:epiphy-api` 中的原生 **`V7` 强类型契约（`dev.epiphy.api.v7.*`）** 为唯一现行标准（脚本过渡期的旧 `v5 / v6` Schema 已归档至 [`docs/archive/`](../../docs/archive/)，不再用于现行开发）。
2. **存储隔离红线**：
   - 权限授权、撤销墓碑、认证模式与模组全局配置必须存放在 `<gameDir>/epiphy-data/` 或 `<gameDir>/config/` 下，严禁存放在 `saves/<world>/` 世界存档内部，亦不得从存档内部导入权限配置。
3. **分组件独立持有文本与控制总线统一拼合红线（严禁硬编码提示与上游堆砌文案）**：
   - 错误报告、游戏内提示、指令反馈（如 `/epiphy` 权限阀与诊断输出）、配置中心与控制面板等涉及玩家可见显示或跨语种排障提示的内容，**严禁在源码中硬编码单语字符串**（须同时支持英文区 `en_us` 与中文区 `zh_cn` 用户）；
   - **各组件独立持有、经控制总线拼合管理**：每个模块（`epiphy-core`、`epiphy-bus`、`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio`、`epiphy-worldops` 等）必须在各自的 `assets/<modid>/lang/{en_us,zh_cn}.json` 中维护属于自身的文本，并在初始化时注册至控制总线的 `BusTextCatalog` 统一拼合管理；**严禁将下游子模块的本地化词条堆放在上游 `epiphy-core` 的语言文件中**（由 `LocalizationAndScriptGuardTest` 与 `EpiphyCommitGate` 自动校验双语键对齐、无硬编码单语提示及无跨层词条越界）。
4. **改动验证**：
   - 修改代码、注释或文档后，必须在仓库根目录运行 `./gradlew check build`，确认 V7 契约、字节码双端隔离、无 Kotlin 标准库捆绑、模块化装配、分模块本地化及工程宪章门禁全部通过；
   - Git 提交信息遵循双语格式：`<subject> [(<scope>)] <中文说明> | <English description>`。

---

## 5. Kotlin / Java 语言分工与 Mixin 选型原则

### 5.1 Kotlin 与 Java 17 混编判断准则（以清晰度与运行形态为准）
1. **何时选用 Kotlin**：
   - 需要利用**文件头声明顶层通用函数 / `inline` 扩展函数**（如 `PoseStack.withPose`、`ControlBusSpi.withDirectCore`）；
   - 适合用密封代数数据类型（`sealed interface`）、不可变配置模型或类型安全构建器表达复杂声明结构时。
2. **何时选用原生 Java 17**：
   - 当不需要顶层函数特性，且用原生 Java 编写更直观清晰、对象与原始类型数组（`float[] / int[] / byte[]`）内存布局更直接可控、无隐式装箱或合成桥接负担时（如顶点批发射器、二进制流编解码、位混合哈希、紧凑几何聚类、底层状态池），应主动选用 Java 17；
   - **`epiphy-object-model`（EOM）全模块必须保持纯 Java 17 与零前置依赖**：EOM 作为未来可独立分发的通用前置库，全模块（含契约模型、编译器、注解处理器、快速门禁、织入器与单元测试）统一采用纯 Java 17 编写，不引入 Kotlin 标准库，不反向依赖 `epiphy-api`、`epiphy-core` 或 `epiphy-bus`，与 `core` / `bus` 的联动保持可选松耦合；
   - **Mixin 功能及紧邻配套层整体优先使用 Java**：所有 `@Mixin` 类、`IMixinConfigPlugin` 插件基类及与 Mixin 直接高频交互的紧邻钩子分发类（如 `Item3DRenderHooks`、`GuiInterceptionHooks`），推荐整体采用 Java 编写，既消除 `@JvmStatic / @JvmField / INSTANCE` 跨语言胶水噪音，获得统一的源码阅读体验，也保证 ModLauncher 极早期类转换阶段不触发语言运行时初始化耦合。

### 5.2 Mixin 与 Forge 钩子选型决策树

在需要介入原版或第三方类行为时，按以下**四条原则依次决策**（前三条决定「用不用、用什么」，第四条决定「功能模块里怎么写」）：

```mermaid
flowchart TD
    Q1{"Forge 原生事件/扩展 API<br/>能否同样清晰地实现？"} -- 能 --> A1["① 使用 Forge 钩子，不引入 Mixin"]
    Q1 -- 不能 --> Q2{"MixinExtras 写法是否<br/>更兼容或更简洁？"}
    Q2 -- 是 --> A2["② 选用 MixinExtras<br/>(@WrapOperation / @WrapWithCondition / @ModifyExpressionValue …)"]
    Q2 -- 否 --> A3["普通 @Inject / @Accessor"]
    A2 --> Q3{"是否必须使用排他语法？<br/>(@Overwrite / 硬 @Redirect)"}
    A3 --> Q3
    Q3 -- "否" --> Q4
    Q3 -- "是，且目标部位极少被其他 Mod 触碰" --> A4["③ 允许，但须写明原因与冲突边界<br/>(charter-approved-exclusive-mixin:)"]
    Q4{"代码位于功能模块？"} -- 是 --> A5["④ 必须使用 Java @V7Envelope + @EomNode 包裹"]
    Q4 -- "否（core 内部访问器等）" --> A6["按原版规范用 Java 写在 .mixins.json"]
```

1. **Forge 原生钩子优先**：
   凡可通过 Forge 标准事件或扩展 API（如 `RenderGuiOverlayEvent`、`ScreenEvent`、`RenderLevelStageEvent`、`IClientItemExtensions` 等）直接实现，且性能无实质差异、代码结构同样清晰的场景，直接采用 Forge 钩子，不额外引入 Mixin。
2. **按优选用 `MixinExtras` 语法**：
   项目中可以使用已随包内嵌的 `MixinExtras`（如 `@WrapOperation`、`@WrapWithCondition`、`@ModifyExpressionValue`、`@ModifyReturnValue`、`@WrapMethod`、`@Share`、`@Local`）。当它在具体场景下确实比传统 Mixin 语法更好（例如兼容性更佳、可避免排他拦截或表达更简洁）时选用；普通 `@Accessor` 或简单 `@Inject` 已足够清晰时，按实际最合适的方式编写。
3. **兼容性底线与高危语法克制**：
   尽可能保障与其他 Mod 的字节码共存兼容。只有在确认**【被修改的目标部位绝大多数 Mod 不会触碰】**且**【技术上必须如此、无其他温和钩子可替代】**的不情愿前提下，才允许使用具有排他性或高冲突风险的语法（如 `@Overwrite`、硬 `@Redirect` 等），并须在注释中以 `charter-approved-exclusive-mixin:` 写明原因与潜在冲突边界。
4. **功能模块独立 Mixin 必须接入 EOM 受管兜底（`@V7Envelope` + 方法级 `@EomNode`）**：
   内部受管对象模型 **Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）**（子工程 `epiphy-object-model`，V7 能力 `object_model@1`，写法详见 [`docs/eom-guide-and-examples.md`](../../docs/eom-guide-and-examples.md)）对功能模块（如 `epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio` 及后续业务子模块）提出以下要求：
   - **插件与注解处理器**：凡携带 Mixin 的功能模块须配置 `annotationProcessor(project(":epiphy-object-model"))` 并令 Mixin 插件继承 `EomMixinPluginBase`；
   - **包裹结构**：行为注入类使用 `@V7Envelope` 顶层信封包裹 `static @Mixin` 类，禁止在功能模块中编写未受管的裸行为 Mixin（纯 `@Accessor` / `@Invoker` 接口放行，显式列于 `.mixins.json`）；
   - **方法级声明**：槽位、侵入度、冷对象模型声明与故障策略（`SWALLOW_AND_FALLBACK` 或 `RECORD_AND_RETHROW`）下沉声明在每个具体注入方法的 `@EomNode` 上；
   - **作用域**：默认 `COMPOSABLE`；确需排他隔离时显式声明 `ISOLATED` 并给出非空 `isolatedSlots`；
   - **信封禁区**：外层 `@V7Envelope` 位于 `mixinPackage` 内且不是目标类的 nestmate，不得声明非常量字段或静态辅助方法；信封内部禁止使用 `@Overwrite` 与 `@Redirect`（需要替换调用时改用 `@WrapOperation`）。

---

## 6. 破坏性改动断代与原生去脚本化原则

1. **上游不为旧调用方式或下游 Bug 无限兜底（严格单向保护，禁止劣化上游）**：
   当架构演进明确引入破坏性变更（如控制总线收口、V7 统一声明契约切换、内部可见性收紧、旧组件退役）时，该不兼容就不兼容，禁止为了让旧调用方“一行不改”而扭曲 `epiphy-core`、`epiphy-bus` 或 `epiphy-api` 的职责形态与接口纯度。
   **修复下游故障时，除非已确证根因属于上游自身缺陷，否则严禁为迁就下游错误调用而修改上游公开签名、将强类型参数退化为 `Object` / `Any?` 或在上游添加兜底兼容分支**；下游调用错误必须且只能在下游自身修正。
2. **存量调用方主动对齐 V7 新契约**：
   功能提供方没有义务无底线适配历史过渡写法。仓库内的存量脚本、案例与下游模块在遇到上游契约升级时，应直接改写对齐当前 V7 标准语法与控制总线现代入口，及时斩断历史兼容债。
3. **禁止将脚本时期的解释器写法机械搬入原生 Mod（纳入自动化门禁）**：
   - 模组内部组件之间严禁把已解析的强类型参数重新装箱进 `Map<String, Any?>` 字符串字典来回二次拆包；
   - 渲染与事件热路径严禁用 `String` 充当状态机分支（须在解析入口一次性归一化为 `enum` 或密封子类型），严禁在 `withDirectCore` 无装箱作用域外包裹会导致 `Result` 装箱的 `runCatching`，严禁依赖魔法数值阈值猜测物理单位（统一走 `V7Units` 量纲系统）；
   - 上述反脚本化规则与分模块本地化检查同步写入自动化测试，不只依赖人工审查。
4. **移植 / 重构变更强制留档与审查制度（不允许跳过）**：
   - 凡在移植、重构、模块化拆分或协议升级过程中，对既有公开能力、指令、子命令、参数或配置项进行**删除、精简或语义更改**，**必须留档**至 [`docs/migration-ledger.md`](../../docs/migration-ledger.md)；
   - 每条台账记录必须如实填写 7 列：`ID | 来源模块 | 变更类型(REMOVED/CHANGED/REPLACED) | 原形态 | 新形态/替代方案 | 原因 | 审查状态(VERIFIED/APPROVED_REMOVED/IN_PROGRESS)`；
   - 未经留档与审查的静默功能删减视为工程事故；`EpiphyCommitGate` 与 `ModuleOwnershipAndBusGuardTest` 在每次提交与 `./gradlew check` 时强制校验台账完整性与子指令元数据齐全性。

---

## 7. GUI 控制面板与可视化平台禁令

游戏内控制面板、新手引导、调试窗口及 EOM 注入点可视化平台在推进过程中必须严格遵守以下专属红线（由 `GuiPlatformAndStudioGuardTest` 自动审查）：

1. **契约层宿主零渗透、GUI 纯基座职责隔离与 EOM 检视模型跨环境复用**：
   - `:epiphy-api` 下的 `dev.epiphy.api.panel.*` 横向面板描述符与控件契约必须保持宿主、渲染 API 与脚本引擎无关，严禁引入 `net.minecraft.*`、`com.mojang.*`、`GuiGraphics`、`Screen`、`AbstractWidget`、`RenderSystem`、`GL11` 或 `GLFW`；
   - **`epiphy-surface2d` 中的 GUI 仅作为通用渲染与交互基座**：`dev.epiphy.surface2d.client.panel.*` 仅负责渲染 [ControlPanelRegistry] 中注册的抽象契约（配置分区、纯数据拓扑图节点/边、概览读数、诊断行），**严禁在 GUI 基座中直接读取 `EomFastGate`、`EomInspectionSnapshot`、`Mixins.getConfigs`、`EpiphyRenderPerfReporter` 或 `debugHub`，严禁在 `epiphy-surface2d` 语言包中越界持有其他模块注入点或业务功能的文案**；各模块往 GUI 里写入什么必须写在各模块自身内部，通过 `:epiphy-api` 接口做可选依赖连接；
   - `:epiphy-object-model` 下的 `dev.epiphy.objectmodel.inspect.*` 注入点与拓扑检视模型（含结构化 JSON 序列化器）必须维持纯 Java 17 零外部子工程与零游戏类依赖，同时向当前游戏内提供器与未来的游戏外 CLI / IDE 插件提供同一份快照 schema。
2. **配置与面板单一事实源及入口演进留档**：
   - 模块配置项与控制面板控件必须维持单一事实源或经单向桥接器自动映射，严禁将同一开关在两套独立注册表中手写双份草稿与落盘逻辑；
   - 替换或升级既有配置界面入口时，必须保留未安装 `epiphy-surface2d` 时的 `epiphy-core` 基础配置界面兜底，并按 §6.4 记入 [`docs/migration-ledger.md`](../../docs/migration-ledger.md)。
3. **瑞士印刷平面构成、《星空》NASA 朋克（NASA-Punk）色板与交互式动效秩序**：
   - **平面构成秩序（融合《终末地》精密工业模切层次与《星空》NASA 朋克，不照抄具体版式与色系）**：采用外层双层钨钢工业壳框与四角扣件、单一顶部深墨控制台栏（`CONSOLE` 横向页签 + 右下 `45°` 斜切选中色块 + 遥测脉冲刻度）、微凹冷钛渐变底槽（`#ECEAE2 -> #E0DDD3`）搭配暖白工程纸分层切角卡片（顶边 `1px` 高光倒角 + 底部投影 + 双段 `[━━━━━ ▪]` 工业顶锚条、`45°` 抗锯齿平流斜纹条）、大字号关键数字读数、连体分段选择器与双色矩形拨片开关；主层级统一使用清晰的自然中文标题，说明文字统一置于标题或输入框正下方，**严禁堆砌意义不明的中英缩写混排、五颜六色的霓虹卡片边框或多重冗余跳转入口，且严禁使用《明日方舟：终末地》标志性高饱和明黄色系（如 `#FFFA00`、`#FFD800`、`#FFE600`、`#FFF200`）**；
   - **NASA 朋克（NASA-Punk）专属语义色板与抗锯齿矢量渲染（`PanelTheme` / `SmoothVectorRenderer`）**：以钛灰微凹底槽（`#E8E5DC`）与暖白工程纸卡片（`#FAF9F5`）为主体纸面，碳素墨黑（`#16181D`）为顶栏与主操作件，辅以群星四色极细扫掠遥测横带；主强调色收敛为**国际宇航橙（Aerospace Orange `#D65A31`）**，允许搭配低饱和**雾钢浅蓝（`#5D8AA8` / `#7CB2D6`）**作为天体测绘仪弧线、地形等高线、遥测刻度及焦点连线脉冲的技术辅助色（深航蓝 `#2E5B88` 用于拓扑主连线，警示红 `#B83A3A` 用于危险/熔断提示），仍严格禁止多高饱和霓虹色混搭与明黄色系；所有斜切块、描边、状态圆点、天体测绘仪背景弧与拓扑连线须经 Java 17 亚像素解析羽化矢量渲染器 `SmoothVectorRenderer` 绘制以消除高 GUI Scale 下的阶梯锯齿；除 `PanelTheme` 令牌定义文件外，`dev.epiphy.surface2d.client.panel.*` 下其余视图与控件类**严禁散落硬编码 8 位 ARGB 十六进制魔法色值字面量**；
   - **动效绑定真实交互与克制工业环境衬底**：基于 `TrackInterpolator`、`SmoothVectorRenderer` 与 `PoseStack.withPose` 的 2D 动效必须优先服务于**界面切入切出、横向页签切角块平滑位移、跨页引导跳转的目标卡片聚焦脉冲、按钮悬停/按压形变、连体分段滑块、矩形拨片开关滑动及拓扑节点选中过渡**；等高线、天体测绘仪圆盘与轻度鼠标视差/伪 3D 倾斜层感**仅限概览控制中心主页面（`OVERVIEW_GUIDE`）使用**，其余子页保持冷钛十字工程底纹；独立 `EpiphyStudioScreen` 与全弹窗必须复用共享动效原语（`PanelIndustrialWidgets` + `PanelMotionController`）、提供可展开下拉列表与全屏 1:1 真实 2D 预览并严格隔离 `renderItem` Z 深度（弹窗渲染前 `flush` 并抬升 Z 坐标）；
   - **EOM 与 Mixin 拓扑链接图示强制要求**：注入点与 Mixin 检查视图严禁退化为纯文本枯燥列表，必须以可视化节点拓扑图（宿主目标类/方法 ➔ 阶段 A 准入裁决 ➔ 阶段 B 拓扑执行链 ➔ `EomFastGate` 槽位及同目标类外部共存 Mixin 连线）直观呈现上下游织入关系与旁路状态。
   - **整体结构保留拓扑**：整体结构显示当前数据源的全部节点及连线。缩放控制绘制细节，聚焦通过视觉强调区分相关节点。静态声明、运行时记录与配置占位在诊断中保留证据来源。回归测试在较大拓扑上断言节点与连线完整，并检查静止画布和相机平移可复用布局。
4. **渲染循环纯读取幂等、裁剪栈配对、单区熔断与治理态诚实边界**：
   - `render()` 方法体内必须保持纯读取幂等：**严禁在 `render(` 中发起网络发包（`EpiphyNetwork.send*`）、同步写盘（`AtomicJsonStore`、`Files.write*`、`saveAndSync`、`commitAndSave`）或触发 EOM 重编译**；
   - 嵌套视口裁剪必须经由配对裁剪栈（`ScissorStack.pushRect(graphics, x, y, width, height)`）在 `try / finally` 中恢复且同步裁剪交互热区，局部矩阵变换必须包裹在 `withPose` 内，且各功能子视图挂载独立的 `RenderFaultCircuitBreaker` 故障降级提示；
   - 顶部状态栏与引导区必须如实呈现当前 `BusOperatingMode`（`GOVERNED_CORE_BUS` / `PASSTHROUGH_CORE_LITE` / `FAULT_QUARANTINED`）；处于 `FAULT_QUARANTINED` 故障隔离态时，所有写操作控件强制进入只读锁定态；
   - EOM 可视化严格区分「类加载期静态字节码织入结构（只读检视）」与「运行期 `EomFastGate` 整数槽热开关 / 熔断计数清零」，不在界面文案中暗示运行期动态重转换已加载类字节码。

---

## 8. 提交前自检清单

按[交接检查](../../docs/engineering-lifecycle-proposal.md#engineering-handoff)复核本轮产生或改变的长期信息。仅存在于聊天或本地审计的关键决定须补入仓库。

- [ ] 从交付快照可以还原相关决定、依据、保留条件、未验证范围和下一步。已取代的结论有明确去向。

- [ ] 已对照原始任务和基线核实目标、保留条件与实际差异，能指出支持结论的证据和未验证项。AI 每次修改后（及提交前）已在本地 `.git/epiphy-audit/` 按固定格式生成与当前 `(HEAD, 工作树/暂存树)` 匹配的留档记录（写明 `宿主 / 模型标识` 身份、职责、变更、删除、文档影响、未完成项与验证结果），且新暴露的工程反面案例已归档入 `counterexamples.md`。
- [ ] 公开表面变更对应的中英文档（`README.md` / `README_EN.md`、`docs/*.md`、`docs/migration-ledger.md`）已完整写清且无断链、未闭合代码块或未完成占位词，并通过 `.githooks/pre-commit`（`EpiphyCommitGate`）提交前硬门禁校验。
- [ ] 改动通用层前，已按 §1 写清「现象 ➔ 机制 ➔ 能力边界 ➔ 案例消费」，通用层没有出现案例词汇；
- [ ] 功能组件严格遵守 §1.2 基座归属红线，未私建重复网络信道、词法分词器、分片资产传输或区块扫描器；
- [ ] 新增或修改的核心及模块关键类注释包含 `已知边界` / `Limitations`，没有 §2.2 禁用措辞，没有把未完成的东西写成已完成；
- [ ] 引用的耗时数字都带 §3 五元组，CI 只断言结构不变量；
- [ ] 版本号只改了 `gradle.properties`，协议对齐原生 `V7` 契约，安全配置没有落进 `saves/<world>/`；
- [ ] 游戏内提示、指令与错误反馈无硬编码单语文案，各组件语言包各自持有并注册至控制总线拼合管理，未堆放在 `epiphy-core`；
- [ ] 已按 §5.1 判断选用 Java 17 还是 Kotlin（Mixin 及紧邻钩子整体优先使用 Java），功能模块内的 Mixin 已用 `@V7Envelope` + `@EomNode` 包裹；
- [ ] 破坏性变更与移植/重构中任何被删除或更改的能力已按 §6.4 完整留档至 `docs/migration-ledger.md` 并通过审查，内部管线无脚本式弱类型字典倒手或热路径字符串枚举；
- [ ] 涉及 GUI 控制面板或 EOM 可视化时，已遵守 §7 专属色板令牌禁令、`render()` 零副作用、裁剪栈配对及纯 Java 17 跨环境检视模型约束；
- [ ] `./gradlew check build` 全部通过，提交信息为双语格式。

## 9. 缺陷驱动的验证优先原则

修复前按风险执行[验证优先与自动审查](../../docs/verification-first.md)。验证原行为、补足上下文、覆盖同一契约的相邻边界，并用等价实现检查误拦。修改既有测试必须记录原契约是否变化及理由，改变契约须附原依据、影响、新契约和替代证据。不得将缺失新符号、无关编译失败、跳过测试或放宽阈值当作修复证据。

### 9.1 反复漏检时的合入条件

同一根因再次逃过审查时，必须在下一次合入前补足判定依据。只改 Skill、增加告诫或只测报告里的那个入口，均不能关闭缺陷。按变更涉及的风险执行以下检查。

1. **生命周期与所有权。** 列出争用同一状态的读写入口，包括批量操作、撤销、恢复和错误清理。确认、提交和回执必须对应同一对象及其版本。用受控交错验证其他写入者先完成、后完成和失败清理的结果。断言最终内容、会话状态与用户反馈。
2. **换写法再验证。** 对静态审查保留一个直接错误、一个行为相同但结构不同的错误、一个相近的合法实现。任一错误逃逸、正例误报或分析未触达目标，相关门禁必须失败。依赖方法间信息时，要说明实际能追踪到哪一层。
3. **证据精度。** 性能结论须保留原始计数、测量窗口与有效性条件。断言测量窗口内没有分配时，必须核对未取整的分配总量，并用已知分配验证计数器确实有效。计数不可用时标明未测，禁止计入达标。改变预热、阈值或样本必须解释旧信号和新对照。
4. **二次验收。** 修复后重跑原行为、变体和合法对照，再执行全仓验证。稳定可判定的断言接入所属模块的 `check`。无法自动化的部分在审计记录写明复验步骤与剩余限制。禁止以单次构建成功代替未执行的验收。

文案微调与无行为变化的排版无需构造并发或性能实验。涉及测试契约变化仍须按 §9 留档。

### 9.2 压力验收与阶段收尾

- 涉及资源上限、故障隔离或数据一致性的改动，先明确正常、饱和、超限、故障与恢复各阶段的预期。核对实际副作用、用户反馈、资源上限、隔离和清理。应当报错、中止或传播的故障不得静默降级。关键不变量失效时停止受影响的路径，无法安全继续时明确终止。未执行的压力场景须标明。
- 阶段收尾必须复核[去留与重写成本](../../docs/engineering-lifecycle-proposal.md#阶段收尾与去留决策)，包括新增门禁和协作规则本身。对删减候选核实消费者、承诺、数据与迁移影响。只审查时仅提出建议。
- 合并、替换或删除检查前，按[门禁退役流程](../../docs/verification-first.md#门禁复核与退役)说明原契约去向及替代证据。仍有效的行为必须继续受保护。证据不足时保留原保障，记录复查条件。修改既有测试仍执行 §9 的契约说明要求。
- **合并与收敛时的状态边界重检（强制）**：重构或合并重复实现时，必须重新检查原本分散在各实现中的**状态边界、失败语义和成立条件**（例如：延迟发布快照与即时外部副作用的事务边界、批内元素互斥与跨批历史校验的成立条件、失败后内部目录是否残留脏数据、共享同一规则的多处检查是否已收敛为单一真值实现），并用失败路径与相邻边界对照测试证明合并后无状态分裂或校验退化。
- **跨操作四维验证原则（强制）**：验证不得停留在单个操作或单个组件完成的静止时刻，涉及状态机、聚合编译、并发可见性或文法解析的改动，必须显式回答并验证以下四个维度：
  1. **聚合（Aggregation）**：各自合法的局部数据组合后，跨边界冲突、环路与传递约束是否仍然成立？
  2. **发布（Publication）**：批量或跨组件写入尚未全部结束时，并发读取者会看到什么中间态，是否存在跨视图撕裂？
  3. **生命周期（Lifecycle）**：在注册、撤销、熔断、重载、复位等完整状态迁移链之间，所有协作组件是否均已清理状态残留？
  4. **消费（Consumption）**：解析器或门禁放行的数据（含数值范围、索引上限、编码边界），是否真的能被下游真实消费者无异常执行？
