# AGENTS.md — Epiphy 仓库 AI 协作入口宪章

> 接手本仓库任何任务前，请先完整阅读本文件及 [`.agent/rules/epiphy-engineering-charter.md`](.agent/rules/epiphy-engineering-charter.md)。更详细的跨模块契约见 [`README-LLM.md`](README-LLM.md) 与 [`docs/control-bus-architecture-proposal.md`](docs/control-bus-architecture-proposal.md)。

处理变更、复核或用户纠偏时，先读 [Epiphy 工程决策与验收 Skill](.agents/skills/epiphy-engineering/SKILL.md)。按工程宪章 §1 确认目标、应保留的行为与验证方法，交付前按 §8 复核。构建只检查已编码的约束。

接手时先读[生命周期模型与交接检查](docs/engineering-lifecycle-proposal.md#engineering-handoff)。判断新功能归属时参阅[设计哲学](docs/design-philosophy.md)。改变决定或暂停工作前，把影响下一次判断的依据、验证缺口和下一步写回仓库。

## 1. 五条硬性工作流准则

1. **先拆解底层机制，再动代码（严禁针对具体结果/特定道具打表层补丁）**
   - 严格遵循 **「底层机制 ➔ 通用能力 ➔ 下游案例」** 的单向分层。
   - 遇到具体物品渲染异常、帧率下降或交互问题时，必须先剥离具体道具与玩法背景，定位底层渲染缓冲、状态机、并发或 I/O 机制问题，在原生引擎与通用层中以通用机制修复。
   - 核心引擎、各功能模块与通用组件的源码、默认参数、API 命名和注释中，严禁出现任何下游测试道具、特定武器部位（如剑、刀、刃、护手）或特定演示着色器/贴图名称。

2. **保持平实自然的陈述文风，默认自己的实现并不完美，并持续沉淀反面案例**
   - 注释和文档应使用通顺、易读的自然语言，如实向阅读者说明：**这段代码处理什么问题、依赖哪些前置条件（线程、生命周期、状态栈）、目前存在哪些已知限制或未覆盖边界**。
   - 严禁使用自夸、说服性修辞或绝对化承诺（禁用词表见工程宪章 §2.2），严禁把尚未实现的保护或未挂接的执行器写成既成事实。
   - **每次修改后固定格式留档、反面案例沉淀与提交前文档拦截**：AI **每次完成仓库修改并验证后**（无论是否立即执行 `git commit`），都必须运行 `java "-Dfile.encoding=UTF-8" tools/EpiphyCommitGate.java record --worktree ...` 在 Git 私有目录 `.git/epiphy-audit/` 生成与当前 `(HEAD, 工作树/暂存树)` 精确匹配的固定格式留档，明确留下**「工具宿主 / 模型或代理身份」**、职责、变更、删除、文档影响、未完成边界与验证证据，并用 `verify --worktree` 确认生效；共享审计文档按实际日期建档为 `docs/audit-YYYY-MM-DD.md` 并在 [`docs/audits.md`](docs/audits.md) 索引（严禁写死特定历史日期文件名）。凡暴露出的反面案例必须记入 [`.agents/skills/epiphy-engineering/references/counterexamples.md`](.agents/skills/epiphy-engineering/references/counterexamples.md) 并补齐门禁；每次 `git commit` 前由 `.githooks/pre-commit` 强制核验文档完整性与匹配留档，缺项或失配直接阻断。

3. **性能声明必须绑定测量方法，禁止拍脑袋写毫秒/纳秒数字**
   - 禁止在注释或文档中书写无测量协议的裸耗时数字。
   - 自动化测试优先断言与硬件无关的**结构复杂度不变量**（如纹理图集分桶后的 `getBuffer` 调用次数、热路径字节码无基本类型装箱、是否误触发全局 `endBatch`）；实机耗时记录必须附带工程宪章 §3 的测量五元组。

4. **恰当选用 Java 17 / Kotlin、严禁脚本式写法与硬编码单语文案**
   - **语言分工**：需要文件头顶层通用函数/`inline` 扩展、密封代数模型（`sealed interface`）或类型安全构建器时选用 **Kotlin**；不需要顶层函数且原始类型数组、字节流、状态池用原生 **Java 17** 写更直观清晰、无隐式装箱时优先选用 Java；**涉及 Mixin 功能及其紧邻钩子/插件层时，推荐整体使用 Java 编写**以获得统一的阅读体验。
   - **原生去脚本化（含自动化门禁）**：以 `:epiphy-api` 的原生 **V7 强类型契约** 为唯一协议标准（旧 v5/v6 已归档淘汰）；严禁在模块内部用 `Map<String, Any?>` 二次拆箱传参、严禁热路径用 `String` 代替 `enum`、严禁在 `withDirectCore` 外包裹 `runCatching` 引发装箱。
   - **分模块独立本地化与总线拼合管理**：错误报告、游戏内提示、指令反馈与 GUI 文案**绝不能硬编码单语字符串**（须兼顾英文区 `en_us` 与中文区 `zh_cn`）；各组件各自持有 `assets/<modid>/lang/{en_us,zh_cn}.json` 并经控制总线 `BusTextCatalog` 统一拼合管理，严禁把子模块文案堆放在上游 `epiphy-core`。

5. **严守编译边界、数据边界与当断则断原则**
   - `epiphy-core` 的 `main` SourceSet 保持无第三方业务 Mod 编译依赖；双端公共与服务端包严禁直接引用客户端专属类（Dedicated Server 安全）；严禁将 `kotlin-stdlib` / `kotlinx-*` 打入模组 Jar。
   - 权限配置与全局设置严禁落入 `saves/<world>/` 内部。
   - **Mixin 选型四原则**：① 可用 Forge 原生钩子直接实现、性能无差异且写法同样清晰时，不使用 Mixin；② 可以使用 `MixinExtras` 语法，在其比传统 Mixin 更合适时选用；③ 尽可能保证兼容性，仅在确认目标部位极少被其他 Mod 触碰且技术上必须如此的不情愿情况下才使用排他语法；④ **功能模块若需独立 Mixin，必须使用 Java `@V7Envelope` + 方法级 `@EomNode` 接入内部 Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM，默认 `COMPOSABLE` 作用域）作准入与熔断兜底**。
   - **严禁为了修复下游 Bug 影响或劣化上游**：除非已确证故障根因属于上游自身缺陷，否则严禁为迁就下游错误调用而修改上游（`epiphy-api` / `epiphy-object-model` / `epiphy-core` / `epiphy-bus`）公开签名、将强类型参数放宽为 `Object`/`Any?` 或追加兼容兜底；下游问题必须只在下游自身修复。
   - **破坏性改动当断则断与强制留档原则**：明确发生架构断代或破坏性变更时，禁止在上游底座或控制总线中堆砌旧兼容壳；存量调用方直接对齐 V7 新契约。凡移植或重构导致任何公开能力、指令、参数或配置被删除/更改，**必须留档**至 [`docs/migration-ledger.md`](docs/migration-ledger.md) 并接受自动化强制审查，不允许跳过。
   - **防碎片化与基座归属强制审查**：理应由基座（`epiphy-api` / `epiphy-core`）承载的通用能力（方块追踪、多路网络、权限与子指令骨架、V7 扁平词条解析、显式资产分片下放、持久化存储与日志），严禁在功能模块内独立造轮子，由 `ModuleOwnershipAndBusGuardTest` 强制拦截。
   - **GUI 控制面板纯基座 SPI 与跨环境 EOM 可视化红线（宪章 §7）**：`dev.epiphy.api.panel.*` 严禁混入游戏/GL 渲染类；`epiphy-surface2d` 的 `dev.epiphy.surface2d.client.panel.*` 严禁直接读取 `EomFastGate`/`EomInspectionSnapshot`/`Mixins.getConfigs`/`EpiphyRenderPerfReporter`/`debugHub`，各模块往 GUI 写入的内容必须写在各模块自身内部（如 `CoreEomPanelContributors`、`BusMixinPanelContributor`）通过 `ControlPanelRegistry` 可选对接；`dev.epiphy.objectmodel.inspect.*` 保持纯 Java 17 零外部工程依赖以便未来游戏外/IDE 工具复用；GUI 视图统一使用 `PanelTheme` 语义令牌、`SmoothVectorRenderer` 亚像素羽化与 `ScissorStack.pushRect` 视口/热区裁剪，严禁终末地明黄色系与散落硬编码 ARGB，`render()` 严禁发包、写盘或重编译。

## 2. 必跑验证门禁

每次完成修改后，在仓库根目录执行：

```bash
./gradlew check build
```

确保以下自动化门禁通过：
- `epiphy-api:test`：通用薄契约层（V7 声明式基座、`PureDataGuard` 严格 `String` 白名单、物理量纲、`PanelAndV7ExporterTest`、`ControlBusSpi` 与 `BusTextCatalog` 跨模块文本拼合、确定性数学与安全二进制线原语）校验；
- `epiphy-object-model:test` (`EomPlanCompilerTest`、`EomMixinApAndWeaverTest`、`EomInspectionSnapshotTest`)：独立纯 Java 17 零前置内核层（Epiphyllum oxypetalum [昙] / `EOM`）五档准入仲裁、Kahn DAG 拓扑、跨环境检视快照 JSON 导出、`@V7Envelope` / `@EomNode` 编译期注解处理、方法级 `slotId` 织入与故障自动熔断单测；
- `epiphy-core:test`（5 域宪章门禁：`EngineeringCharterGuardTest`、`LocalizationAndScriptGuardTest`、`ModuleOwnershipAndBusGuardTest`、`GuiPlatformAndStudioGuardTest`、`SecurityAndCommitGateGuardTest`，及 `PublicApiBytecodeContractTest`）：动态反向案例隔离、反自夸词表拦截、全模块关键类边界说明检查、Mixin 排他注解与 EOM 兜底守卫、Bus 仲裁边界与组件自洽守卫、**GUI 纯基座零越界与 `PanelTheme` 令牌/`render()` 纯只读守卫、分模块双语词表自治对齐与零硬编码中文守卫、反脚本化热路径守卫、真 Git 预提交钩子集成及 `.class` 公开 ABI 基线守卫**；
- `epiphy-core:test` (`ClientSubsystemsRegressionTest`、`BytecodeSafetyGuardTest`、`CoreInfrastructureRobustnessTest`)：客户端着色器/栈水位回归、全服唯一 `NativeBlockTrackerService` 共享方块追踪回归、Dedicated Server 字节码隔离、`withDirectCore` 无装箱字节码校验、`core-bus` 握手故障 `FAULT_QUARANTINED` 隔离回滚与外置存储/日志故障注入测试；
- `epiphy-bus:test`：原生权限阀（三态作用域、防回滚撤销墓碑、`namegrant` 二次确认、真实调用源甄别、双语本地化反馈）、控制总线治理与 `IMixinConfig.getTargets()` 反向审计单测；
- `epiphy-surface2d:test` (`ControlPanelViewModelTest` / `Surface2DModuleRegressionTest` / `StudioAndOverviewTest`)、`epiphy-fx3d:test`、`epiphy-audio:test` & `epiphy-worldops:test` (`WorldOpsModuleRegressionTest` / `WorldOpsStudioConsumerTest`)：控制面板纯基座状态机与裁剪栈回归、独立 `EpiphyStudioScreen` 8 能力双向导出与草稿校验、2D/3D/空间音频/纯服务端空间批处理独立模块回归、V7 模板预编译与强类型绑定、自定义着色器填充、音频二进制帧编解码与 Dedicated Server 安全校验；
- `verifyNoBundledKotlin` / `verifySurface2DJar` / `verifyFx3DJar` / `verifyAudioJar` / `verifyWorldOpsJar` / `verifyBusJar` / `verifyModularArchitectureAndBundle`：非空基数防空转字节码边界扫描、`epiphy-api` 薄契约纯度检查、`epiphy-object-model` 纯 Java 17 零前置独立产物校验、反碎片化模块归属检查、无 Kotlin 运行时重复打包、JPMS 零分裂包、编译依赖倒置以及 `core-bus` / `core-lite` / `bundle` 装配校验。
