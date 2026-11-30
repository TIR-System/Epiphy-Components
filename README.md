# Epiphy (`epiphy`) — Minecraft 1.20.1 模块化视听表现与服务端基础设施模组

[中文 (默认)](README.md) · [English](README_EN.md) · [AI 协作宪章](AGENTS.md) · [EOM 对象模型与受管 Mixin 手册](docs/eom-guide-and-examples.md) · [控制总线架构规范](docs/control-bus-architecture-proposal.md) · [原生迁移工程计划书](docs/native-mod-migration-plan.md) · [渲染子系统规范](docs/rendering-subsystem-roadmap.md) · [跨上下文交接指南](README-LLM.md) · [许可证 (RAL 1.6)](LICENSE.md)

面向 **Minecraft 1.20.1 · Forge 47.2+ · Kotlin for Forge 4.12.0+ · Sinytra MixinBooster** 构建的模块化原生模组体系（**Kotlin 2.2.21 + Java 17** 混编）。  
它面向整合包与下游模组，提供**屏幕弹幕与自定义 2D 面板**、**不依赖 `CodeChickenLib` 的物品 3D 外观与空间特效**、**3D 空间音频控制**，以及**带损坏隔离锁与复制存档分叉保护的外置存储底座**；同时支持**单 JAR 聚合包（`epiphy-bundle`）一键安装**与**按需分散安装**两种形态。

> [!IMPORTANT]
> **安装方式、分支与兼容性契约**
> 1. **两种安装形态**：懒得拆选可以直接将单个聚合包 **`epiphy-<版本>-bundle.jar`** 放入 `mods/`（内含 Core + Surface2D + 3DFX）；需要按需裁剪（如专用服务端或仅需部分组件）时，可放入核心包 `epiphy`，再按需搭配 `epiphy-surface2d` 或 `epiphy-fx3d`。
> 2. **KubeJS 联动推荐模式**：安装 KubeJS 时，`epiphy-core` 会自动激活软兼容插件并暴露全局网关 **`EpiphyNative`**（同时提供缺失即报错指明 `modId` 的 `require*` 入口，以及返回 `null` 便于自写降级的 `get*` 入口）。通过 KubeJS 脚本调用原生 Mod 接口是长期支持的推荐用法。
> 3. **V6 协议暂时过渡映射声明**：旧版 **PROTO v6** 声明语法不会在底层维护双套并行的冲突引擎，而是通过**独立前置映射层**暂时映射至 V7 单一内核运行，保留若干版本作为过渡期后整层移除（开启配置中的 `deprecationWarnings` 可查看迁移提醒；过渡期结束后不兼容的旧版边缘特性不再逆向修补）。
> 4. **历史纯 KubeJS 脚本归档与单向升级**：纯 KubeJS 脚本与沙盒测试已归档于 **`legacy-kubejs`** 分支（Tag `v6.3.0-kubejs-eol`）并进入 **EOL**（无共存期、无 Maintenance LTS）；**不保证从原生 Mod 降级回旧脚本版时数据可读**，升级前请先备份存档与 `epiphy-data/`。
> 5. **仅支持 Forge**：基于 `Forge 47.2+` 与 `Kotlin for Forge`，**暂不推出 Fabric 版**。

---

## 快速上手：V7 通用声明式 API（`dev.epiphy.api.v7`）

V7 把原先分散在 2D、3D、音频里的声明方式收敛到同一套规则下：写模组时直接调用 **Kotlin / Java 强类型 API**，写 KubeJS 脚本时直接传入**普通配置对象**；两者都会进入同一条静态校验与两阶段加载管线，把常见错误挡在运行之前：

- **值自带单位，少踩错填坑**：距离写 `"30 block"` 或 `"12 px@64"`，时间写 `"20 tick"` 或 `"1000 ms"`，角速度写 `"90 deg/s"`（速率基准固定为每秒 `/s`），颜色写 `"#E89B24"`。同维度单位会自动换算，把时间填进距离字段会在加载期直接报错。
- **不写模组小版本号，也不用重复手抄 `requires`**：只需在步骤里写明要调用的能力（如 `fx3d.item`、`audio.field`、`surface2d.hud`），加载器会自动推导依赖并核对已安装模块与能力主版本。
- **私用与全局导出分开**：只在当前清单内部复用的贴图/材质放 `locals`（`$locals.*`）；想开放给其他清单共享的放 `define`（强制归属 `<owner>:` 命名空间、禁止跨所有者覆盖、禁止引用私有的 `$locals.*` / `$vars.*`，重载或卸载时按清单整批原子撤销）。
- **静态绑定与运行期触发分开**：给物品绑 3D 图层、给方块绑声场属于静态操作，加载完立即生效；弹幕、世界特效等运行期操作加载时仅登记为模板，不会一进游戏就误弹出，等实际事件触发时再执行。
- **具体效果归预设，底层机制归能力**：例如“三正交面片星芒”作为底层通用能力 `fx3d.point_instance`（锚点几何实例化）的一个预设参数来注册，不把具体视觉形态做成独立能力主体。

### 示例 1：在 Kotlin / Java 模组中调用 V7 强类型 API

```kotlin
// 创建一个归属于 "example_pack" 命名空间的 V7 清单
// programId 用于后续单独触发运行期模板，或在重载/卸载时整批撤销本清单注册的内容
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {

    // 1. 局部材质：仅当前清单内部可见，不写入全局注册表，避免与其他清单重名
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))

    // 2. 全局定义：导出给其他清单共享，自动补全为 "example_pack:flare_mat"
    //    规则：define 内部禁止引用文件私有的 $locals.* 或 $vars.*，防止跨文件引用失效
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))

    //    将具体的“三正交面片星芒”注册为底层能力 fx3d.point_instance 的预设参数
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",                // 可选基础形态：quad / cross2 / cross3 / octa
        "mat" to "example_pack:flare_mat"   // 引用上面导出的全局材质
    ))

    // 3. 公共默认值：跨组件共享的分组，以及仅作用于运行期触发操作的信封默认值
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(
        tier = "high",                      // 词表：low / normal / high / critical / system
        lifeMode = "timed",                 // 词表：timed / persistent / manual / channel
        priority = 80,
        cost = 2                            // 配额限制：单步 <= 24，单清单运行期累计 <= 600
    )

    // 4. 带量纲变量：引用处自动执行维度校验
    variable("effectRadius", V7Values.blocks(30.0)) // 30 格距离（WORLD_LENGTH）
    variable("fadeDur", V7Values.ticks(20.0))       // 20 tick = 1000 ms（DURATION）

    // 5. 执行步骤（全部严格同构：on / op / target / meta / params）

    // [STATIC_LOAD] 加载阶段立即执行：为目标物品绑定 3D 图层
    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf(
            "mat" to "\$locals.materials.ribbon_glow" // 引用本清单局部材质
        )
    )

    // [STATIC_LOAD] 加载阶段立即执行：为目标方块绑定空间声场
    step(
        on = V7Capability.AUDIO_FIELD.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf(
            "range" to "\$vars.effectRadius",         // 自动校验为 WORLD_LENGTH
            "fadeIn" to "\$vars.fadeDur"              // 自动校验为 DURATION 并换算为毫秒
        )
    )

    // [RUNTIME_DISPATCH] 加载阶段仅登记模板，不会在加载瞬间直接弹出 HUD
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),          // 局部覆盖运行期信封字段
        params = mapOf(
            "duration" to "3000 ms",                  // 也可直接写带单位字面量
            "text" to "系统已就绪"                      // 显式归属 STRING 维度，防止 "#FF0000" 等文案被误解析
        )
    )
}

// 两阶段加载：Phase 1 锁内预演并提交状态 -> Phase 2 锁外按阶段分流派发；任一步异常自动回滚
val report = runtime.loadBatch(listOf(manifest))

// 在实际游戏事件触发时，显式运行该清单登记的运行期模板
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "player_interact"))

// 卸载或重载时，按 programId 原子撤销本清单的全部全局定义与运行期模板
runtime.revokeProgram("demo_prog")
```

### 示例 2：在 KubeJS 脚本中通过 `EpiphyNative` 使用

```js
// 1. 查询某项能力或加速域的当前可用状态
//    返回值：AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH
var status = EpiphyNative.checkCapability('fx3d.item', 2)

// 2. 获取原生子模块门面
//    - require* 系列：未安装对应子模组时直接抛出指明缺失 modId 的可读异常（避免 "Cannot call method of null"）
//    - get* 系列：缺失时返回 null 并记一次性告警，适合自行编写纯 JS 回退路径的脚本
var item3d = EpiphyNative.requireItem3D()

// 3. 对不可信纯数据清单做静态预演校验（检查结构、单位、配额与模块依赖，不改变当前运行状态）
var checkRes = EpiphyNative.validateV7Program({
  format: 7,
  owner: 'example_pack',
  defaults: {
    common: { namespace: 'example_pack', group: 'demo_group' },
    runtime: { tier: 'normal', lifeMode: 'timed', cost: 1 },
    vars: {
      effectRadius: '30 block',             // 带距离单位；若误填入时长字段会在校验期直接拒绝
      fadeInTime: '20 tick'                 // 同维度自动换算为 1000 ms
    }
  },
  run: [
    {
      on: 'audio.field',                    // 能力域（大小写统一规范化）
      op: 'bind',                           // 操作动词（受 on × op 合法矩阵约束）
      target: 'example_pack:demo_block',
      params: {
        range: '$vars.effectRadius',        // 引用带量纲变量
        fadeIn: '$vars.fadeInTime'
      }
    }
  ]
})

// 校验未通过时，checkRes.errors 会列出全部具体错误原因
if (!checkRes.valid) {
  console.warn('[Epiphy V7] 清单校验失败: ' + checkRes.errors.join('; '))
}
```

> [!NOTE]
> **当前执行器挂接进度**：V7 通用基座（解析器、校验器、两阶段加载/回滚重播引擎与 `EpiphyNative` 网关）已完成并投入验证，可直接调用 `validateV7Program(...)` 做契约校验；各 2D / 3D / 音频子模块的运行期 `V7CapabilityExecutor` 将在后续里程碑按模块挂接。在对应执行器未注册前，调用 `loadV7Programs(...)` 会明确返回 `EXECUTOR_NOT_REGISTERED` 并拒绝加载，不静默丢弃步骤。

---

## 工程模块结构与核心子系统机制

```text
.
├── AGENTS.md                 # AI 协作入口宪章（前置机制拆解、平实注释规范、测量协议、Mixin 四原则与断代原则）
├── epiphy-api/               # 公共薄契约层（Thin Contract，零游戏依赖，不含编译器实现）
│   └── dev.epiphy.api.*      #   V7 通用基座与 object_model@1（v7.*）、ControlBusSpi & DirectCoreWindow（bus.*）、Epiphy Object Model / EOM 纯声明契约（objectmodel.*）、PROTO v6 契约、BoundedCache、TrackInterpolator、PlaneRayProjector
├── epiphy-object-model/      # Epiphyllum oxypetalum [昙]（Epiphy Object Model / EOM）：独立纯 JVM 五级准入仲裁、Kahn DAG 拓扑编排、冷多继承展平与异常熔断编译核，随底座嵌合
├── epiphy-core/              # 核心基础设施子工程（modId: epiphy，嵌合 epiphy-object-model 后即为极简无控制总线底座 core-lite）
│   ├── src/main/             #   AtomicJsonStore、EpiphyDataManager、异步限频日志、可插拔配置中心、五元组遥测聚合、通用着色器注册服务、音频访问器、带握手隔离回滚的 CoreKernelBridge
│   └── src/compat/           #   EpiphyKubeJSPlugin：暴露受控网关 EpiphyNative（支持 -Depiphy.devMode=true 直通门控、六态可用性决策、V7 与 EOM 接口）
├── epiphy-bus/               # 控制总线独立子工程（在打包期与 epiphy-core + epiphy-object-model 嵌合为标准受控底座 core-bus）
│   └── src/main/             #   GovernedControlBus、原生三态权限阀 NativePermissionValve & 外置撤销墓碑、准备后非空反向 Mixin 审计器 ForeignMixinAuditor
├── epiphy-surface2d/         # 同级独立模块（modId: epiphy_surface2d，独立 Mixin 接入 EOM 安全兜底，兼容 core-bus 与 core-lite）
│   ├── src/main/             #   NativeTextBatchEngine、FboCachePool & SurfaceFboCompositor、Forge 界面事件 + 受管槽位/贴图 Mixin、抗锯齿蒙版填充、世界平面视线求交
│   └── src/compat/           #   ModernUiGlyphCaptureBackend：可选 ModernUI SDF 字形捕获适配
├── epiphy-fx3d/              # 同级独立模块（modId: epiphy_fx3d，内置原生 fx3d.item V7 执行器与 EOM Mixin 兜底，兼容 core-bus 与 core-lite）
│   └── src/main/             #   NativeItem3DEngine（4 槽可重入局部缓冲 + 有界 LRU 缓存 + 受控声明式 Material 注册）、Fx3DItemV7Executor、ProceduralItemMeshBuilder、NativeWorld3DBatchRenderer
├── epiphy-bundle/            # 聚合构建工程（同时产出 core-bus、core-lite 以及通过 Forge Jar-in-Jar 组装的全量单包 epiphy-<ver>-bundle.jar）
└── docs/                     # PROTO v6 Schema (proto_v6_schema.json)、渲染路线图、迁移计划书（含 §5.4 光影分层与 §5.5 V7 协议规划）与历史归档
```

### 核心子系统技术机制与已知边界

1. **存储、配置、日志与诊断底座 (`epiphy-core` · `dev.epiphy.core.*`)**
   - **`AtomicJsonStore<T>`**：先写入同目录 `.tmp` 并执行 `FileChannel.force(true)` 刷盘后再移动替换；区分“文件未创建”与“文件损坏”；正本解析失败时尝试从 `.bak` 恢复，若正本与备份均损坏则重命名为 `.corrupt.<ts>.bak` 并置 `corruptLocked` 拒写标志，防止内存默认状态覆盖现场（仅针对单进程写盘场景，不提供跨进程文件锁）。
   - **`EpiphyDataManager` & `EpiphyConfig`**：管理 `<gameDir>/epiphy-data/` 外置目录与 `<gameDir>/config/epiphy-*.toml` 双端配置，拦截写入 `saves/<world>/` 内部的安全配置路径；通过比对存档内 `epiphy_world_id.json` 与外部 `meta.json` 的路径记录，在检测到复制存档时自动分叉独立目录。
   - **`EpiphyLogEngine`、`EpiphyDebugHub` & `EpiphyRenderPerfReporter`**：通过有界阻塞队列在独立守护线程写盘，支持按时间窗口折叠重复日志并在进退存档时切换日志目录；配套环形数组耗时采样器 `RollingNanoSampler`、单提供者异常隔离的诊断汇总中心，以及带运行环境五元组与 512 帧 P50/P95/Max CPU 提交段统计的性能报告导出器（游戏内配置页可一键生成至 `epiphy-data/logs/render-perf-report.md`）。
   - **V7 通用运行时与统一能力表**：`EpiphyModuleRegistry` 与 `EpiphyBridgeRegistry` 共用强类型 `AcceleratorDomain` / `V7Capability` 及唯一 `Locale.ROOT` 小写规范化入口；`V7ProgramRuntime` 在锁内执行影子预演与状态提交、在锁外执行阶段分流派发与 `reloadAll` 异常重播恢复。
2. **2D 平面合成与富文本模块 (`epiphy-surface2d` · `dev.epiphy.surface2d.*`)**
   - **`NativeTextBatchEngine`**：在单渲染帧内对相同文本片段与 SDF 偏好组合做字形捕获去重（跨帧刷新以跟随动态字体图集重排与分辨率缩放），在 Java 侧计算逐字偏移并在各深度阶段内部按 `RenderType` 分桶归并提交，支持 4 档描边精度及可选 ModernUI SDF 适配。
   - **`FboCachePool` & `SurfaceFboCompositor`**：按 32px 步进分桶管理 `TextureTarget` 离屏缓冲，使用预乘 Alpha（`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`）缓解半透明边缘二次混合发暗问题，并在 `finally` 中重新绑定主 `RenderTarget`（注：2D HUD/Screen 阶段安全；3D 世界平面与光影共存时的 FBO 保护策略见 [`docs/native-mod-migration-plan.md`](docs/native-mod-migration-plan.md) §5.4）。
   - **界面分层与贴图重映射**：容器背景/前景层与普通 `Screen` 夹心使用 Forge 原生事件（`ContainerScreenEvent` / `ScreenEvent`），并在 `ContainerScreenEvent.Render.Foreground` 内通过独立 `pushPose / popPose` 平移 `(-guiLeft, -guiTop)` 归一化回屏幕绝对坐标；仅单槽位底/顶叠加保留轻量 `AbstractContainerScreenSlotMixin`；`GuiGraphicsMixin` 在 `innerBlit` 入口按当前活跃 `Screen` 实例隔离替换纹理路径。
3. **三维物品与空间特效模块 (`epiphy-fx3d` · `dev.epiphy.fx3d.*`)**
   - **`NativeItem3DEngine` & `NativeItem3DBridge`**：基于原版 `ShaderInstance` 与 4 槽位可重入局部 `BufferSource` 槽池提交声明式物品 3D 图层，支持嵌套 BEWLR 渲染且不打断外部容器多槽位共享批次；`RenderType` 缓存受 LRU 上限（256）约束，通过受控声明式 `registerMaterial(id, spec)` 暴露命名材质预设，不向脚本暴露原生 `RenderStateShard` 回调。
   - **`NativeWorld3DBatchRenderer`**：内置单位圆周与球壳有界预烘焙模板缓存及 64 槽线性插值螺旋发射器；`acquireWorldBuffer` 与 `emitVert` 统一对齐 `DefaultVertexFormat.NEW_ENTITY` 与原版发光着色器，兼顾原版与 Oculus / Monocle 等光影扩展顶点管线。
4. **客户端音频访问器与游戏内配置界面 (`epiphy-core` · `dev.epiphy.client.*`)**
   - 通过编译期生成的 `@Accessor` 接口访问 `SoundEngine` 声道映射与 `AbstractSoundInstance` 属性，在播放受管音乐时暂停 `minecraft:` 命名空间背景音乐；提供游戏内模组列表可直达、按已安装模块自动聚合分区的 `EpiphyConfigScreen` 可视化设置页。

---

## 运行前置与构建门禁

### 运行时前置
- **必需**：`Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+`（`MixinExtras` 已通过 Jar-in-Jar 随包内嵌）
- **可选软兼容**（已安装时自动启用桥接，未安装时保持基础功能运行）：`KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

### 本地构建与自动化校验
需要 **JDK 17**（Gradle 会自动从 `~/.jdks` 检测）：

```bash
./gradlew check build
```

`check` 任务自动执行全 7 个子模块的工程门禁（含 `epiphy-object-model:test` 与 `epiphy-bus:test`）：
1. `epiphy-api:test`（`ProtoV6ContractAndAliasTest`、`ApiPrimitivesAndPlaneRaycastTest`、`V7ProgramBaseTest`）：对照 [`docs/proto_v6_schema.json`](docs/proto_v6_schema.json) 校验 V6 契约与别名上限、SemVer 2.0 预发布序、模块能力契约表，以及 V7 基座全套契约（量纲换算与跨维度拒绝、强类型 API 与纯数据 IR 同构、执行器缺失拦截、`STATIC`/`RUNTIME` 分流、锁外派发并发无死锁、Phase 2 异常回滚与 `reloadAll` 重播恢复、`define` 拦截 `$locals`/`$vars`、全链路大小写规范化、`V7Capability` 矩阵绑定门禁、词表与 `cost` 配额）；
2. `epiphy-core:test`（`EngineeringCharterGuardTest`、`CoreInfrastructureRobustnessTest`、`ClientSubsystemsRegressionTest`、`BytecodeSafetyGuardTest`）：执行动态反向案例隔离检查、平实注释/主干文档禁词与无依据耗时拦截、Mixin 高危注解守卫、文件 I/O 故障注入、`requireAccelerator` 缺失模块诊断、`checkCapabilityAvailability` V7/加速域分表检查、`PoseStackWatermark` 含 `size == 0` 弹空恢复、音频单调终态观测与 Dedicated Server 字节码隔离校验；
3. `epiphy-surface2d:test`（`Surface2DModuleRegressionTest`）：覆盖按界面实例隔离的纹理重映射、图集分桶与逐帧刷新，以及基于内嵌 `rhino-forge` 的 JS vs Native 双路径对等测试矩阵（3 种逐字抖动、`typewriter` 合并子段切片、`outline` 4 档质量与颜色继承、`fade` `split`/`blur` 扩散与阴影阈值）；
4. `epiphy-fx3d:test`（`Fx3DModuleRegressionTest`）：覆盖 4 槽可重入局部缓冲池与异常退栈释放、声明式材质预设与有界 `renderTypeCache`、`acquireWorldBuffer` 的 `NEW_ENTITY` 顶点格式对齐、`emitHelix` 64 槽线性插值连续性，以及 JS vs Native 物品 3D 顶点数/材质键/变换指纹对等性；
5. 产物与模块化架构门禁（`verifyNoBundledKotlin`、`verifySurface2DJar`、`verifyFx3DJar`、`verifyModularArchitectureAndBundle`）：检查未打入 `kotlin/` `kotlinx/` 标准库字节码、各模块 JPMS 零拆分包、同级模块零横向耦合、`META-INF/mods.toml` 前置声明、完整 Mixin `refmap` 映射、严格 UTF-8 编码，以及 `epiphy-bundle` 聚合清单有效性。

---

## 作者与许可证 (Authors & License)

- **Epiphy-iLLUMs**：项目发起人、玩法设计、核心维护者；负责核心功能设计与实现、工程结构制定、模块化构思、纠错与重构方向。
- **Gemini 4 系列** / **Claude 5.5 系列**：架构协助、组件开发、纠错与优化建议。
- **DeepSeek**：吉祥物（Mascot）。

本项目源码与文档适用 **RAL 1.6（Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6）**，完整条款以 [`LICENSE.md`](LICENSE.md) 中文正式文本为准。

> [!TIP]
> **下游 KubeJS `.js` 脚本免许可证声明**  
> 由于 KubeJS 的 `.js` 脚本在整合包分发时原本就需要将明文源码直接下载到玩家的电脑上，因此**基于 KubeJS 和 Epiphy 组件编写的下游 `.js` 脚本无需声明许可证**。
