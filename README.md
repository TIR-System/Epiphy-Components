# Epiphy (`epiphy`) — Minecraft 1.20.1 模块化视听表现与服务端基础设施模组

[中文 (默认)](README.md) · [English](README_EN.md) · [AI 协作宪章](AGENTS.md) · [原生迁移工程计划书](docs/native-mod-migration-plan.md) · [渲染子系统规范](docs/rendering-subsystem-roadmap.md) · [跨上下文交接指南](README-LLM.md) · [许可证 (RAL 1.6)](LICENSE.md)

面向 **Minecraft 1.20.1 · Forge 47.2+ · Kotlin for Forge 4.12.0+ · Sinytra MixinBooster** 构建的模块化原生模组体系（**Kotlin 2.2.21 + Java 17** 混编），支持**按需分散安装**与**单 JAR 聚合包（`epiphy-bundle`）**双形态分发。  
本项目提供 V7 通用声明式协议与 API 基座、声明式 2D/3D 视觉合成管线、离屏 FBO 缓存池、Forge 界面事件与单槽位夹心注入、按界面实例隔离的 GUI 贴图重映射、不依赖 `CodeChickenLib` 的原生物品 3D 渲染钩子、基于 Mixin `@Accessor` 的 OpenAL 3D 声源控制，以及带损坏隔离锁与世界分叉检测的外置存储底座。

> [!IMPORTANT]
> **分支说明与兼容性契约**
> 1. **历史纯 KubeJS 脚本归档位置**：过渡期的纯 KubeJS 脚本与沙盒测试已归档于 **`legacy-kubejs`** 分支（Tag `v6.3.0-kubejs-eol`）；当前 **`main` 分支为独立原生模组主仓库**。
> 2. **无共存期、单向升级**：原生 Mod 正式发布后纯 KubeJS 版直接进入 **EOL**（无共存期、无 Maintenance LTS）；**不保证从原生 Mod 降级回旧 KubeJS 版时数据可读**，升级前请先备份存档与 `epiphy-data/`。
> 3. **KubeJS 联动推荐模式**：安装 KubeJS 时，`epiphy-core` 会激活软兼容插件并暴露顶层网关 **`EpiphyNative`**（同时提供强依赖 `require*` 诊断入口与可选 `get*` 探测入口）。通过 KubeJS 调用原生 Mod 接口是官方推荐并长期支持的用法。
> 4. **V6 协议过渡期映射声明**：旧版 **PROTO v6** 声明语法不会在核心内核中维护双套实现，而是通过**独立前置映射层**暂时映射至 V7 内核运行，保留若干版本作为迁移过渡期后整层移除（可在配置中开启 `deprecationWarnings` 查看迁移提示；过渡期结束后不兼容的旧版边缘特性不再逆向修补）。
> 5. **仅支持 Forge**：基于 `Forge 47.2+` 与 `Kotlin for Forge`，**暂不推出 Fabric 版**。

---

## 工程模块结构与核心能力概览

```text
.
├── AGENTS.md                 # AI 协作入口宪章（强制前置机制拆解、平实注释规范、测量协议与 Mixin 选型三原则）
├── epiphy-api/               # 公共契约与纯算法层（零 Minecraft/Forge 依赖，独立运行单测）
│   └── dev.epiphy.api.*      #   V7 通用基座（v7.*）、PROTO v6 契约、AcceleratorDomain、EpiphyModuleRegistry、BoundedCache、TrackInterpolator、PlaneRayProjector、遥测 SPI
├── epiphy-core/              # 共享基础设施核心底座（modId: epiphy，产出独立核心包）
│   ├── src/main/             #   AtomicJsonStore、EpiphyDataManager、异步限频日志、可插拔配置中心、五元组遥测聚合、通用着色器注册服务、音频访问器、共享 V7ProgramRuntime
│   └── src/compat/           #   EpiphyKubeJSPlugin：暴露顶层入口 EpiphyNative（含强依赖 require*、能力可用性检查与 V7 基座接口）
├── epiphy-surface2d/         # 同级独立模块（modId: epiphy_surface2d，单向依赖 api + core）
│   ├── src/main/             #   NativeTextBatchEngine、FboCachePool & SurfaceFboCompositor、Forge 界面事件 + 单槽位 Mixin、抗锯齿蒙版填充、世界平面视线求交
│   └── src/compat/           #   ModernUiGlyphCaptureBackend：可选 ModernUI SDF 字形捕获适配
├── epiphy-fx3d/              # 同级独立模块（modId: epiphy_fx3d，单向依赖 api + core）
│   └── src/main/             #   NativeItem3DEngine（4 槽可重入局部缓冲 + 有界 RenderType 缓存 + 受控声明式 Material 注册）、ProceduralItemMeshBuilder、NativeWorld3DBatchRenderer
├── epiphy-bundle/            # 单文件聚合发行包工程（通过 Forge 原生 Jar-in-Jar 组装 epiphy-<ver>-bundle.jar，支持单包安装与分散安装双形态）
└── docs/                     # PROTO v6 Schema (proto_v6_schema.json)、渲染路线图、迁移计划书（含 §5.4 光影分层与 §5.5 V7 协议规划）与历史归档
```

---

## V7 通用声明式协议与 API 基座（`dev.epiphy.api.v7`）

V7 面向开发者提供**强类型 API 前端**（`V7Program.create(...)`），面向引擎校验、跨端传输与未来 DataPack JSON 收敛为**同构纯数据 IR（`V7ProgramManifest`）**。当前阶段已完成 `epiphy-api` / `epiphy-core` 通用基座与校验/分流/撤销引擎，各渲染与音频业务子模块的运行期执行器将按里程碑逐步挂载。

### 核心契约规则

1. **能力归原语，结果归预设**：具体视觉或玩法效果（例如三正交面片星芒）作为底层通用能力（如 `fx3d.point_instance`）的预设参数提供，而不作为独立能力主体命名。
2. **仅声明能力契约，不暴露模块发行号**：清单不写模组小版本号，也不手抄独立的 `requires` 块；加载器自动从 `run[].on` 与 `define.presets[].capability` 推导依赖并查询模块能力表：
   - 提供方仅支持唯一主版本时自动绑定；支持多个主版本时要求显式写 `<capability>@<major>`（主版本精确匹配）。
3. **命名空间隔离与私有引用拦截**：
   - `locals` 仅限本清单 `run` 通过 `$locals.<path>` 复用，不进入全局注册表，并具备循环引用检测；
   - `define` 写入全局表时强制带 `<owner>:` 前缀，跨 `owner` 覆写一律拒绝，同 `owner` 默认 `reject`（热重载可显式声明 `onConflict = REPLACE`）；`define` 内部禁止引用 `$locals.*` 或 `$vars.*`；
   - 所有全局定义绑定 `sourceProgramId`，卸载或重载时按来源整批原子撤销。
4. **带量纲变量与静态维度校验**：
   - 支持 `"30 block"`、`"20 tick"`、`"1000 ms"`、`"90 deg/s"`、`"32 px@64"`、`"#E89B24"` 等带量纲字面量与强类型工厂 `V7Values.*`；速率基准固定为每秒（`/s`），同维度内无损换算，跨维度赋值在校验期直接拒绝；
   - 文本类字段（如 `surface2d.hud` 的 `text`）显式标注 `STRING` 维度，防止普通文案被误解析为颜色或时长。
5. **统一 `run[]` 结构、`on × op` 矩阵与两阶段分流执行**：
   - 所有执行步骤采用同构结构：`{ on, op, target?, meta?, params }`，受 `V7OperationMatrix` 合法矩阵、`tier` / `lifeMode` 词表及 `cost` 配额（单步 `<= 24`、单清单运行期累计 `<= 600`）约束；
   - **Phase 1（锁内影子预演）**完成全部校验、执行器交叉核查与快照提交；**Phase 2（锁外派发）**严格区分 `STATIC_LOAD`（立即执行 `applyStatic`）与 `RUNTIME_DISPATCH`（仅登记模板 `registerRuntimeTemplate`，由运行期显式调用 `triggerRuntimeSteps` 触发）；
   - `loadBatch` / `reloadAll` 若在锁外派发阶段抛异常，自动恢复锁内状态快照、撤销失败清单并重播旧清单恢复外部执行器副作用。

### 用法示例

#### 1. Kotlin / Java 强类型 API 前端
```kotlin
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",
        "mat" to "example_pack:flare_mat"
    ))
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(tier = "high", lifeMode = "timed", priority = 80, cost = 2)
    variable("effectRadius", V7Values.blocks(30.0))
    variable("fadeDur", V7Values.ticks(20.0))

    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf("mat" to "\$locals.materials.ribbon_glow")
    )
    step(
        on = V7Capability.AUDIO_FIELD.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf("range" to "\$vars.effectRadius", "fadeIn" to "\$vars.fadeDur")
    )
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),
        params = mapOf("duration" to "3000 ms", "text" to "系统已就绪")
    )
}

// 静态校验 / 两阶段加载 / 运行期显式触发 / 原子撤销
val report = runtime.loadBatch(listOf(manifest))
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "event"))
runtime.revokeProgram("demo_prog")
```

#### 2. KubeJS 纯数据入口（`EpiphyNative` 网关）
```js
// 检查能力或加速域可用性（返回 AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH 等）
var status = EpiphyNative.checkCapability('fx3d.item', 2)

// 强依赖获取模块门面（缺失时抛出指明未安装 modId 的可读异常；需要优雅降级时使用 get* 系列）
var item3d = EpiphyNative.requireItem3D()

// 对不可信纯数据清单执行静态预演校验 / 加载 / 重载 / 显式触发运行期模板 / 撤销
var checkRes = EpiphyNative.validateV7Program({
  format: 7,
  owner: 'example_pack',
  defaults: {
    common: { namespace: 'example_pack', group: 'demo_group' },
    runtime: { tier: 'normal', lifeMode: 'timed', cost: 1 },
    vars: { effectRadius: '30 block' }
  },
  run: [
    {
      on: 'audio.field',
      op: 'bind',
      target: 'example_pack:demo_block',
      params: { range: '$vars.effectRadius', fadeIn: '1000 ms' }
    }
  ]
})
```

> [!NOTE]
> **当前执行器挂载边界**：`EpiphyNative.validateV7Program(...)` 已可直接用于静态契约、量纲与配额校验；`loadV7Programs(...)` 会校验对应能力的 `V7CapabilityExecutor` 是否已挂载，在具体业务子模块执行器尚未注册前会如实返回 `EXECUTOR_NOT_REGISTERED` / 拒绝加载，不静默丢弃步骤。

---

## 核心子系统说明

1. **存储、配置、日志与诊断底座 (`epiphy-core`)**
   - **`AtomicJsonStore<T>`**：先写入同目录 `.tmp` 并执行 `FileChannel.force(true)` 刷盘后再移动替换；区分“文件未创建”与“文件损坏”；正本解析失败时尝试从 `.bak` 恢复，若正本与备份均损坏则重命名为 `.corrupt.<ts>.bak` 并置 `corruptLocked` 拒写标志（仅针对单进程写盘场景，不提供跨进程文件锁）。
   - **`EpiphyDataManager` & `EpiphyConfig`**：管理 `<gameDir>/epiphy-data/` 外置目录与 `<gameDir>/config/epiphy-*.toml` 双端配置，拦截写入 `saves/<world>/` 内部的安全配置路径；通过比对存档内 `epiphy_world_id.json` 与外部 `meta.json` 的路径记录，在检测到复制存档时分叉独立目录。
   - **`EpiphyLogEngine`、`EpiphyDebugHub` & `EpiphyRenderPerfReporter`**：通过有界阻塞队列在独立守护线程写盘，支持按时间窗口折叠重复日志并在进退存档时切换日志目录；配套环形数组耗时采样器 `RollingNanoSampler`、单提供者异常隔离的诊断汇总中心，以及带运行环境五元组与 512 帧 P50/P95/Max CPU 提交段统计的渲染性能报告导出器（可在游戏内配置页一键生成至 `epiphy-data/logs/render-perf-report.md`）。
2. **2D 平面合成与富文本模块 (`epiphy-surface2d`)**
   - **`NativeTextBatchEngine`**：在单渲染帧内对相同文本片段与 SDF 偏好组合做字形捕获去重（跨帧刷新以跟随动态字体图集重排与分辨率缩放），在 Java 侧计算逐字偏移并在各深度阶段内部按 `RenderType` 分桶归并提交。
   - **`FboCachePool` & `SurfaceFboCompositor`**：按 32px 步进分桶管理 `TextureTarget` 离屏缓冲，使用预乘 Alpha（`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`）缓解半透明边缘二次混合发暗问题，并在 `finally` 中重新绑定主 `RenderTarget`。
   - **界面分层与贴图重映射**：容器背景/前景层与普通 `Screen` 夹心通过 Forge 原生事件（`ContainerScreenEvent` / `ScreenEvent`）挂载，并在 `ContainerScreenEvent.Render.Foreground` 内通过独立压栈归一化回屏幕绝对坐标系；仅单槽位底/顶叠加保留轻量 `AbstractContainerScreenSlotMixin`；`GuiGraphicsMixin` 在 `innerBlit` 入口按当前活跃 `Screen` 实例隔离替换纹理路径。
3. **三维物品与空间特效模块 (`epiphy-fx3d`)**
   - **`NativeItem3DEngine` & `NativeItem3DBridge`**：基于原版 `ShaderInstance` 与 4 槽可重入局部 `BufferSource` 槽池提交声明式物品 3D 图层；`RenderType` 缓存采用有界 LRU（上限 256）；通过受控声明式 `registerMaterial(id, spec)` 暴露命名材质预设（不向脚本开放裸 `RenderStateShard` 回调）。
   - **`NativeWorld3DBatchRenderer`**：提供单位圆周/球壳有界预烘焙模板缓存与 64 槽线性插值螺旋发射器，并统一对齐 `DefaultVertexFormat.NEW_ENTITY` 以兼顾原版与 Oculus / Monocle 等光影扩展格式管线（光影分层兼容方案详见 [`docs/native-mod-migration-plan.md`](docs/native-mod-migration-plan.md) §5.4）。
4. **客户端音频访问器与游戏内配置界面 (`epiphy-core`)**
   - 通过编译期生成的 `@Accessor` 接口访问 `SoundEngine` 声道映射与 `AbstractSoundInstance` 属性，在播放受管音乐时暂停 `minecraft:` 命名空间背景音乐；提供游戏内模组列表可直达、按已安装模块自动聚合分区的 `EpiphyConfigScreen` 设置页。

---

## 运行前置与构建命令

### 运行时前置
- **必需**：`Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+`（`MixinExtras` 已通过 Jar-in-Jar 随包内嵌）
- **安装形态**：可单独放入聚合包 `epiphy-<ver>-bundle.jar`（内嵌 Core + Surface2D + 3DFX），或按需分散放入 `epiphy`、`epiphy-surface2d`、`epiphy-fx3d` 独立包
- **可选软兼容**（已安装时自动启用桥接，未安装时保持基础功能运行）：`KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

### 本地构建与门禁测试
需要 **JDK 17**（Gradle 会自动从 `~/.jdks` 检测）：

```bash
./gradlew check build
```

`check` 任务自动执行全模块工程门禁：
1. `epiphy-api:test`（`ProtoV6ContractAndAliasTest`、`ApiPrimitivesAndPlaneRaycastTest`、`V7ProgramBaseTest`）：校验 PROTO v6 契约与别名上限、SemVer 2.0 预发布序、模块能力表，以及 V7 基座全部约束（量纲换算/跨维度拦截、强类型 API 与纯数据 IR 同构、执行器缺失拦截、`STATIC`/`RUNTIME` 分流、锁外派发无死锁、Phase 2 异常回滚与 `reloadAll` 重播恢复、`$locals`/`$vars` 防逃逸、全链路大小写规范化、`V7Capability` 矩阵绑定门禁、词表与 `cost` 配额）；
2. `epiphy-core:test`（`EngineeringCharterGuardTest`、`CoreInfrastructureRobustnessTest`、`ClientSubsystemsRegressionTest`、`BytecodeSafetyGuardTest`）：执行动态反向案例隔离、平实注释/主干文档禁词与无依据耗时拦截、Mixin 高危注解守卫、文件 I/O 故障注入、`requireAccelerator` 缺失模块诊断、`checkCapabilityAvailability` V7/加速域分表校验、`PoseStackWatermark` 含空栈恢复、音频单调终态观测与服务端字节码零客户端引用检查；
3. `epiphy-surface2d:test`（`Surface2DModuleRegressionTest`）：覆盖按界面实例隔离的纹理重映射、图集分桶与逐帧刷新，以及 JS vs Native 双路径对等测试矩阵（3 种逐字抖动、`typewriter` 合并子段切片、`outline` 4 档质量与颜色继承、`fade` `split`/`blur` 扩散与阴影阈值）；
4. `epiphy-fx3d:test`（`Fx3DModuleRegressionTest`）：覆盖 4 槽可重入局部缓冲池与异常释放、声明式材质预设与有界 `renderTypeCache`、`acquireWorldBuffer` 的 `NEW_ENTITY` 顶点格式对齐、`emitHelix` 64 槽线性插值连续性，以及 JS vs Native 物品 3D 顶点数/材质键/变换指纹对等性；
5. 产物与架构门禁（`verifyNoBundledKotlin`、`verifySurface2DJar`、`verifyFx3DJar`、`verifyModularArchitectureAndBundle`）：校验未打入 `kotlin/` `kotlinx/` 字节码、各模块 JPMS 零拆分包、同级模块零横向耦合、`META-INF/mods.toml` 前置声明、完整 `refmap` 映射、UTF-8 编码完整性，以及单包 `epiphy-bundle` 聚合清单有效性。

---

## 作者与许可证 (Authors & License)

- **Epiphy-iLLUMs**：项目发起人、玩法设计、核心维护者；负责核心功能设计与实现、工程结构制定、模块化构思、纠错与重构方向。
- **Gemini 4 系列** / **Claude 5.5 系列**：架构协助、组件开发、纠错与优化建议。
- **DeepSeek**：吉祥物（Mascot）。

本项目源码与文档适用 **RAL 1.6（Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6）**，完整条款以 [`LICENSE.md`](LICENSE.md) 中文正式文本为准。

> [!TIP]
> **下游 KubeJS `.js` 脚本免许可证声明**  
> 由于 KubeJS 的 `.js` 脚本在整合包分发时原本就需要将明文源码直接下载到玩家的电脑上，因此**基于 KubeJS 和 Epiphy 组件编写的下游 `.js` 脚本无需声明许可证**。
