# README-LLM — AI 协作者工程准则与跨上下文交接指南

新会话先从[生命周期模型与交接检查](docs/engineering-lifecycle-proposal.md#engineering-handoff)恢复项目背景。接手时核对当前分支、未提交差异、任务边界和最近的验证证据。无法从仓库确认的推断须标注为待验证。

> 涉及 EOM 行为编译或 GUI 热接管时，参阅[设计推演与验收计划](docs/eom-behavior-forking.md)。分叉执行仍待验证，现状以源码、[手册](docs/eom-guide-and-examples.md)和[总纲](docs/next-stage-evolution-roadmap.md)为准。

> **最高优先级必读**：动笔前必须先阅读根目录 [`AGENTS.md`](AGENTS.md) 与 [`.agent/rules/epiphy-engineering-charter.md`](.agent/rules/epiphy-engineering-charter.md)。  
> 修改任何 `.js` 脚本前，须同时阅读 [`docs/kube-mods-rhino-es5-es6-compatibility.md`](docs/kube-mods-rhino-es5-es6-compatibility.md)。  
> **KubeJS 生命周期区分**：纯 KubeJS 脚本格式的功能提供版（`legacy-kubejs` 分支）已明确 **EOL**；但通过 KubeJS 调用原生 Mod 暴露的功能（`src/compat` 网关）为**长期受支持、欢迎贡献与反馈**的用法（除非未来 KubeJS 不再作为新版 MC 主流脚本工具）。历史阶段规划与旧版 `v6` Schema 已归档至 [`docs/archive/`](docs/archive/)。

---

## 1. 核心架构哲学与写作铁律（编译门禁强制执行）

### 1.1 「底层机制 ➔ 通用能力 ➔ 下游案例」单向分层
- **问题降维流程**：遇到具体游戏截图、报错或性能瓶颈时，必须先将表层现象还原为底层机制问题（如渲染缓冲刷新时序、深度/混合状态契约、线程可见性、文件原子替换），再设计参数化的通用引擎能力，最后由下游案例通过 V7 公开配置消费。
- **严禁案例概念倒灌**：允许由具体目标效果反推需要补充什么通用能力，但**严禁**将特定案例的坐标、配色、着色器名、贴图名或具象器械部位概念（如 `imperius_test`、`epiphy_cosmos`、剑、刀、刃、护手等）写入通用引擎模块或 `kubejs/*/通用组件/` 的代码、默认参数、API 命名与注释中。`EngineeringCharterGuardTest` 会自动提取案例目录标识并反向扫描。

### 1.2 默认不完美假设与平实自然的注释风格
- **如实陈述机制与边界**：默认自己编写的代码存在未覆盖的边界条件。注释应使用流畅、易读的自然语言，清楚说明这段代码做了什么、依赖什么调用前提（如线程归属、生命周期阶段），以及当前有哪些已知局限或折中（包含 `已知边界` 或 `Limitations`）。
- **禁止自夸、说服性修辞与无依据耗时承诺**：禁止在注释或主干文档中使用主观吹捧词、绝对化断言或未绑定测量方法的裸耗时数字（具体禁用词表与五元组协议见 [`.agent/rules/epiphy-engineering-charter.md`](.agent/rules/epiphy-engineering-charter.md) §2.2 & §3）。

### 1.3 Kotlin 与 Java 17 语言选型及原生去脚本化铁律
- **按表达清晰度与运行特征选语言**：
  - **Kotlin**：用于文件头声明顶层通用函数/`inline` 扩展（如 `withPose`、`withDirectCore`）、不可变代数数据类型（`sealed interface`）与 V7 类型安全 DSL；
  - **Java 17**：当不需要顶层函数，且用原生 Java 编写原始数组运算、顶点缓冲提交、二进制编解码或紧凑状态表更直观清晰、无隐式装箱负担时，主动选用 Java 17；**凡涉及 Mixin 功能（`@Mixin`、`IMixinConfigPlugin` 及直接被 Mixin 调用的紧邻钩子分发类）推荐整体使用 Java 编写**，保持阅读体验统一并避免极早期类转换触发额外运行时依赖。
- **杜绝脚本式移植惯性（由单测门禁守护）**：
  - 全面采用 **V7 强类型契约**（淘汰旧 v5/v6）；模块内部直接传递强类型对象与 `enum`，禁止倒回 `Map<String, Any?>` 二次拆箱，禁止热路径字符串匹配分支，禁止在 `withDirectCore` 外套 `runCatching`。

### 1.4 分模块独立本地化与控制总线拼合管理
- 错误报告、游戏内提示、指令反馈与配置界面文案**严禁硬编码单语字符串**，须兼顾英文区（`en_us`）与中文区（`zh_cn`）用户；
- 各组件各自维护 `assets/<modid>/lang/{en_us,zh_cn}.json` 并在启动时向控制总线 `BusTextCatalog` 注册拼合，严禁将下游功能模块的文案堆放在上游 `epiphy-core` 语言包中。

---

## 2. 原生模组工程结构与字节码边界 (`Minecraft 1.20.1 · Forge 47.2.20+`)

1. **模块划分**：
   - `epiphy-api`：通用薄契约层（Thin Contract，零子工程依赖、零 Minecraft/Forge 依赖，不含重型编译器实现），包含 **V7 通用声明式基座与量纲系统（`dev.epiphy.api.v7.*`，含 `PureDataGuard` 严格 `String` 白名单与 `V7CanonicalExporter`）**、**通用 GUI 纯基座 SPI 契约与注册表（`dev.epiphy.api.panel.*`）**、**控制总线契约与窄视图特权窗口（`dev.epiphy.api.bus.*`）**、**跨组件文本拼合目录（`dev.epiphy.api.i18n.BusTextCatalog`）**、`AcceleratorDomain`、`EpiphyModuleRegistry`、`BoundedCache`、`TrackInterpolator` / `SceneVarValue` / `SceneTrackSpec`、`PlaneRayProjector`、`DeterministicHash`、`SphereClusterMerger`、`WorldOpsGeometry`、`BinaryWire`、`SemVer` 与遥测 SPI。
   - `epiphy-object-model`：独立纯 Java 17 零前置受管对象模型与冲突仲裁拓扑库（代号 **Epiphyllum oxypetalum [昙]**，全称 **`Epiphy Object Model` / `EOM`**，零 Kotlin 标准库依赖、零子工程依赖、零游戏类依赖，编译期仅面向 Sponge Mixin），自包含 `dev.epiphy.objectmodel.api.*` 契约与 `@V7Envelope` / `@EomNode` 注解、双阶段编译器、跨环境检视快照与 JSON 导出器（`dev.epiphy.objectmodel.inspect.*`）、`EomMixinPluginBase`、编译期注解处理器与 `postApply` 方法级快速门禁织入；既可作为独立前置库分发，也可通过可选软联动桥（`EomOptionalIntegration` / `ControlBusSpi.eomBridge`）与 `epiphy-core` 和 `epiphy-bus` 协同。
   - `epiphy-core` + `epiphy-bus`（`modId: epiphy`）：
     - 开发期分离编译（`core` 零依赖 `bus`），`epiphy-core` 统一承载外置存储（含持久化 `.corrupt.lock` 隔离锁）、`shared-assets/` 内容寻址分片资产显式下放（含客户端 256 MB LRU 缓存）、原版数据包 V7 自动加载（`data/<ns>/epiphy_v7/*.json`）、异步日志、诊断中心、通用着色器、脚本数据边界规范化器（`ScriptDataNormalizer`）、自身向 GUI 纯基座贡献的 `CoreEomPanelContributors` 与全服唯一 `NativeBlockTrackerService`（含 `LevelChunkBlockChangeMixin` 与 `NativeBlockTrackerSavedData`）；发行期提供嵌合受控底座 **`core-bus`**（内含原生三态权限阀、`PermissionPolicy.AUTHORIZED` 细粒度授权、双语本地化 `/epiphy` 指令中心、外置撤销墓碑、每次校验世代号的 `DirectCoreWindow`、经 `IMixinConfig.getTargets()` 的反向 Mixin 审计与 `BusMixinPanelContributor`、握手故障 `FAULT_QUARANTINED` Fail-Closed 隔离）与极简底座 **`core-lite`**（共用 `modId = "epiphy"` 互斥）；
     - `src/compat`（**长期受支持**）：可选 KubeJS 软兼容网关，暴露受控接口 `EpiphyNative`（`core-lite` 与 `core-bus` 均可用 `submitV7Program` / `upsertV7Program`）、`EpiphyMath`、`EpiphyControlBus`（受限网关 `KubeJsControlBusGateway`，不暴露裸 `GovernedControlBus`）以及各功能模块按需注册的纯数据门面（`EpiphySurface2D`、`EpiphyFX3D`、`EpiphyAudio`、`EpiphyWorldOps`；遵循断代原则，不为已 EOL 的纯 KubeJS 功能提供旧版保留历史伪装壳）。
   - `epiphy-surface2d`（`modId: epiphy_surface2d`）、`epiphy-fx3d`（`modId: epiphy_fx3d`）、`epiphy-audio`（`modId: epiphy_audio`）与 `epiphy-worldops`（`modId: epiphy_worldops`，纯服务端、零 Mixin、零反射）：编译期单向依赖 `:epiphy-api`、`:epiphy-core`（携带 Mixin 的模块另依赖 `:epiphy-object-model`）、彼此零横向耦合且零依赖 `:epiphy-bus` 的可插拔功能模块（完整承载双端 V7 `surface2d.hud`、`surface2d.block`、`fx3d.item`、`fx3d.world`、`fx3d.point_instance`、`audio.field`、`world.ops` 执行器，其中 `epiphy-surface2d` 同时提供仅面向 `:epiphy-api` 契约的通用控制面板纯基座 `EpiphyControlPanelScreen`（默认 `Num Lock` 或 `/epiphy surface2d panel` 呼出）、独立可视化创作台 `EpiphyStudioScreen`（经控制台入口或 `/epiphy surface2d studio [targetId]` 呼出，草稿存放在 `<gameDir>/epiphy-data/studio-drafts/`）与亚像素羽化矢量渲染器 `SmoothVectorRenderer`），同时兼容 `core-bus` 与 `core-lite`；`epiphy-bundle` 组装单包 `bundle`（含 `core-bus` + `surface2d` + `fx3d` + `audio` + `worldops` + `mixinextras-forge`）、`core-bus`、`core-lite` 与独立纯 Java `epiphy-<ver>-object-model.jar`。
2. **Kotlin for Forge (`4.12.0`)、Mixin 四原则与断代边界**：
   - 运行时复用 KFF `4.12.0` 提供的 `Kotlin 2.2.21`、`kotlinx-coroutines-core 1.10.2` 与 `kotlinx-serialization-json 1.9.0`，构建产物严禁自行打包 `kotlin/` 或 `kotlinx/` 字节码（由 `verifyNoBundledKotlin` 门禁检查）。
   - `runForDist` 为 `inline` 函数，`EpiphyMod` 与双端共享包严禁在字节码中直接引用 `net.minecraft.client.*` 或 `com.mojang.blaze3d.*`（由 `BytecodeSafetyGuardTest` 检查）。
   - 矩阵栈推弹须使用带 `try / finally` 的 `PoseStack.withPose`。
   - 功能模块携带 Mixin 时须配置 `annotationProcessor(project(":epiphy-object-model"))` 并令插件继承 `EomMixinPluginBase`；行为注入类须使用 Java `@V7Envelope` + 方法级 `@EomNode`（默认 `COMPOSABLE`）注册内部 `EOM` 受管单元作准入与故障策略兜底（纯 `@Accessor` / `@Invoker` 接口放行并显式列于 `.mixins.json`）。

---

## 3. KubeJS 调用脚本运行时约束（`kube-mods/rhino`）

通过 KubeJS 脚本调用原生 Mod 接口（及仓库 `kubejs/` 下保留的联动/配方脚本）运行在 `dev.latvian.mods.rhino` 解释器下，须遵循 [`docs/kube-mods-rhino-es5-es6-compatibility.md`](docs/kube-mods-rhino-es5-es6-compatibility.md)：

1. **变量声明统一使用 `var`**：禁用 `let` / `const`。
2. **禁用失效语法与缺失常量**：禁用 `Math.PI` 等 8 个 Rhino 缺失常量（使用 `global.EpiphyMath` 或显式数值常量）、禁用 `??` / `??=`、对象属性简写、计算属性、展开语法 `...`、默认参数及 `class` / `async`。

---

## 4. 数据存储边界与客户端信任划分

1. **存档外独立存储（硬性安全红线）**：运行态目录 `<gameDir>/epiphy-data/`（`worlds/<worldSlug>/{permissions,revocations,auth_mode,meta}.json`、`worlds/<worldSlug>/logs/`、`worlds_index.json`、`shared-assets/`、`client-asset-cache/`）与 `<gameDir>/config/` 下的 6 份独立 `ForgeConfigSpec` 文件（`epiphy-{common,client}.toml`、`epiphy_{surface2d,fx3d,audio}-client.toml`、`epiphy_worldops-common.toml`）均严格位于存档外部，严禁将安全配置存放在 `saves/<world>/` 内部。
2. **客户端信任边界**：身份认证、权限判定（直接核验真实 `ServerPlayer` 与 OP 列表，不信任 `CommandSourceStack.hasPermission`）及持久化落盘均以服务端为准。

---

## 5. 版本管理、构建门禁与 Git 规范

1. **单一真值源（SSOT）**：
   - 模组发行版本唯一源：[`gradle.properties`](gradle.properties) 中的 `mod_version`；
   - 声明式协议与能力契约唯一源：`:epiphy-api` 中的原生 **`V7` 契约（`dev.epiphy.api.v7.*`）**。
2. **本地构建与验证命令**：执行 `./gradlew check build` 运行全套 JUnit 契约测试、工程宪章守卫、字节码双端隔离守卫与 Jar 打包门禁；所有文本均使用无 BOM 的 **UTF-8** 编码。
3. **Git 双语提交规范**：`<subject> [(<scope>)] <中文说明> | <English description>`。
4. **许可证约束（RAL 1.6）**：本仓库源码与文档适用 [`LICENSE.md`](LICENSE.md)（RAL-1.6），新增源码文件须保留标准许可证头部声明。
