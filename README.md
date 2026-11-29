# Epiphy (`epiphy`) — Minecraft 1.20.1 视听表现与服务端基础设施模组

[中文 (默认)](README.md) · [English](README_EN.md) · [AI 协作宪章](AGENTS.md) · [原生迁移工程计划书](docs/native-mod-migration-plan.md) · [渲染子系统规范](docs/rendering-subsystem-roadmap.md) · [跨上下文交接指南](README-LLM.md) · [许可证 (RAL 1.6)](LICENSE.md)

面向 **Minecraft 1.20.1 (Forge 47.2+)** 的原生模组体系（基于 **Kotlin for Forge 4.12.0+** 与 **Sinytra MixinBooster**）。  
它用来为整合包和模组提供**屏幕弹幕与自定义 2D 界面**、**不依赖 CodeChickenLib 的物品 3D 外观与空间特效**、**3D 空间音频控制**，以及**带自动备份恢复与存档分叉保护的外置数据存储**。

> [!IMPORTANT]
> **安装方式与兼容性说明**
> - **两种装法二选一**：想省事可以直接把单个聚合包 **`epiphy-<版本>-bundle.jar`** 放进 `mods/`（里面已经打好了 Core、Surface2D、3DFX）；需要按需裁剪（例如服务端不需要 2D/3D 渲染）时，也可以只放 `epiphy` 核心包，再按需补放 `epiphy-surface2d` 和 `epiphy-fx3d`。
> - **与 KubeJS 配合**：装了 KubeJS 后会自动开启软联动，并提供全局入口 **`EpiphyNative`**。通过 KubeJS 脚本调用本模组是长期支持的推荐用法。
> - **旧版纯 KubeJS 脚本**：历史纯脚本版本已封存在 **`legacy-kubejs`** 分支（Tag `v6.3.0-kubejs-eol`），不再维护；**从原生模组降级回旧脚本版不保证数据兼容**，升级前请先备份存档和 `epiphy-data/`。
> - **V6 协议过渡期**：旧版 **V6** 语法不会在底层维护两套冲突代码，而是通过一层**独立的暂时映射适配器**转接到新版 V7 上运行，保留几个版本方便过渡，后续会整体移除（在配置里打开 `deprecationWarnings` 可以查看迁移提醒）。
> - **平台范围**：仅支持 **Forge 1.20.1**，暂无 Fabric 计划。

---

## 模块一览

| 模块 | `modId` | 负责什么 |
| :--- | :--- | :--- |
| **`epiphy-api`** | *(公共库)* | 零游戏依赖的纯契约与算法库：V7 声明式基座、带单位的数值校验、缓存池、射线求交、插值器、模块能力注册表 |
| **`epiphy-core`** | `epiphy` | 共享核心底座：防损坏外置 JSON 存储、复制存档自动分叉、异步限频日志、游戏内统一配置页、通用着色器管理、3D 音频控制、KubeJS `EpiphyNative` 网关 |
| **`epiphy-surface2d`** | `epiphy_surface2d` | 2D 平面与文字模块：逐字富文本合批（装了 ModernUI 自动支持 SDF）、离屏 FBO 面板缓存、容器/普通界面夹心钩子、按界面隔离的贴图替换、世界 2D 平面点击求交 |
| **`epiphy-fx3d`** | `epiphy_fx3d` | 3D 物品与空间特效模块：物品 3D 环绕几何与覆层（自带 4 层嵌套隔离缓冲，不打断背包其他格子的合批）、受控声明式材质注册、世界空间 3D 几何批发射 |
| **`epiphy-bundle`** | *(聚合包)* | 通过 Forge 原生 Jar-in-Jar 把上面几个模块打成一个 JAR，方便整合包一键分发 |

---

## V7 通用声明式 API 怎么用

V7 把原来分散在 2D、3D、音频里的声明方式统一到了一套规则里。写模组时可以直接用 **Kotlin / Java 强类型 API**，写 KubeJS 脚本时直接传**普通配置对象**就行，引擎会在加载前帮你把常见错误拦下来：

- **直接写带单位的值，不怕填错**：距离写 `"30 block"` 或 `"12 px@64"`，时间写 `"20 tick"` 或 `"1000 ms"`，转速写 `"90 deg/s"`，颜色写 `"#E89B24"`。同类型单位会自动换算，如果把时间误填进距离字段，加载时会直接告诉你哪里填错了。
- **不用操心模组小版本号，也不用重复抄依赖**：你只需要写自己要调用哪项能力（比如 `fx3d.item`、`audio.field`、`surface2d.hud`），加载器会自动核对对应模块有没有安装、能力版本对不对得上。
- **私用和公用分开，不会互相覆盖**：只在当前文件里复用的材质放 `locals`（用 `$locals.xxx` 引用）；想开放给别的脚本一起用的放 `define`（强制带上你的 `owner:` 前缀，别人改不了你的，重载时也会帮你整批清干净，不留残留）。
- **静态绑定和运行时触发分开**：给物品绑 3D 外观、给方块绑音效这类静态操作，加载完立刻生效；弹幕、世界特效这类需要按事件触发的操作，加载时只会先登记成模板，等你真正触发时才显示，不会一进游戏就弹满屏幕。
- **具体效果做成预设，不硬塞成独立能力**：像“三正交面片星芒”这类具体视觉形态，作为底层“锚点几何实例化（`fx3d.point_instance`）”能力的一个预设参数来写，之后换棱晶、符文片都复用同一套机制。

### 示例 1：在 Kotlin / Java 模组中用 V7 API

```kotlin
// 创建一个归属于 "example_pack" 命名空间的 V7 清单
// programId 用于后续单独触发或整批撤销本清单注册的内容
val manifest = V7Program.create(owner = "example_pack", programId = "demo_prog") {

    // 1. 局部材质：只在当前清单内部复用，不会写入全局注册表，也不怕和别人重名
    localMaterial("ribbon_glow", mapOf(
        "texture" to "epiphy:textures/effect/glow_ribbon.png",
        "blend" to "additive"
    ))

    // 2. 全局定义：开放给其他清单引用，会自动补全为 "example_pack:flare_mat"
    //    注意：define 里不能引用私有的 $locals.* 或 $vars.*，避免跨文件引用失效
    defineMaterial("flare_mat", mapOf(
        "texture" to "epiphy:textures/effect/star_flare.png",
        "blend" to "additive"
    ))

    //    把具体的“三正交星芒”注册为底层通用能力 fx3d.point_instance 的一个预设
    definePreset("cross3_flare", V7Capability.FX3D_POINT_INSTANCE.id, mapOf(
        "shape" to "cross3",                // 形态参数：quad / cross2 / cross3 / octa
        "mat" to "example_pack:flare_mat"   // 引用上面刚导出的全局材质
    ))

    // 3. 公共默认值：跨组件共享的分组与运行期信封默认参数
    commonDefaults(namespace = "example_pack", group = "demo_group")
    runtimeDefaults(
        tier = "high",                      // 优先级档位：low / normal / high / critical / system
        lifeMode = "timed",                 // 生命周期：timed / persistent / manual / channel
        priority = 80,
        cost = 2                            // 单步开销配额（单步上限 24，单清单累计上限 600）
    )

    // 4. 带单位的复用变量：引用处会自动校验量纲是否匹配
    variable("effectRadius", V7Values.blocks(30.0)) // 30 格距离（WORLD_LENGTH）
    variable("fadeDur", V7Values.ticks(20.0))       // 20 tick = 1000 ms（DURATION）

    // 5. 按序编排具体操作（全部使用统一结构：on / op / target / meta / params）

    // [静态操作] 加载完成时立刻给指定物品绑定 3D 图层
    step(
        on = V7Capability.FX3D_ITEM.id,
        op = "bind",
        target = "example_pack:demo_tool",
        params = mapOf(
            "mat" to "\$locals.materials.ribbon_glow" // 引用本清单的局部材质
        )
    )

    // [静态操作] 加载完成时给指定方块绑定空间音效（$vars.* 会自动校验单位）
    step(
        on = V7Capability.AUDIO_FIELD.id,
        op = "bind",
        target = "example_pack:demo_block",
        params = mapOf(
            "range" to "\$vars.effectRadius",         // 期望距离：校验通过
            "fadeIn" to "\$vars.fadeDur"              // 期望时长：校验通过并换算为毫秒
        )
    )

    // [运行期模板] 加载时仅登记不弹出，等游戏内事件到来时再显式触发
    step(
        on = V7Capability.SURFACE2D_HUD.id,
        op = "open",
        target = "hud",
        meta = mapOf("includeOnce" to true),          // 局部覆盖运行期信封参数
        params = mapOf(
            "duration" to "3000 ms",                  // 也可直接写带单位字符串
            "text" to "系统已就绪"                      // 文本字段受 STRING 维度保护，不会被误当成颜色或时间
        )
    )
}

// 两阶段加载：先整体校验再执行，失败会自动回滚，不会留下半吊子状态
val report = runtime.loadBatch(listOf(manifest))

// 在真正需要弹出 HUD 的游戏事件里手动触发该清单的运行期模板
runtime.triggerRuntimeSteps("demo_prog", mapOf("source" to "player_interact"))

// 卸载或热重载时，按 programId 一次性撤销该清单导出的全部定义与绑定
runtime.revokeProgram("demo_prog")
```

### 示例 2：在 KubeJS 脚本中通过 `EpiphyNative` 使用

```js
// 1. 先检查某项能力是否就绪
//    返回值会明确告诉你状态：AVAILABLE / MODULE_MISSING / CLIENT_ONLY_ON_SERVER / EXECUTOR_NOT_REGISTERED / VERSION_MISMATCH
var status = EpiphyNative.checkCapability('fx3d.item', 2)

// 2. 获取原生模块门面
//    - require* 系列：如果玩家漏装了对应模块，直接报出缺哪个 modId，不用对着 "Cannot call method of null" 瞎猜
//    - get* 系列：缺失时返回 null，适合你想自己写纯 JS 降级逻辑的场景
var item3d = EpiphyNative.requireItem3D()

// 3. 对一份纯数据清单做静态预演检查（检查语法、单位、配额与模块依赖，不改动运行状态）
var checkRes = EpiphyNative.validateV7Program({
  format: 7,
  owner: 'example_pack',
  defaults: {
    common: { namespace: 'example_pack', group: 'demo_group' },
    runtime: { tier: 'normal', lifeMode: 'timed', cost: 1 },
    vars: {
      effectRadius: '30 block',             // 变量自带单位，填到非距离字段会直接报错
      fadeInTime: '20 tick'                 // 自动换算为 1000 ms
    }
  },
  run: [
    {
      on: 'audio.field',                    // 要调用的能力域
      op: 'bind',                           // 操作类型（受合法矩阵检查）
      target: 'example_pack:demo_block',    // 绑定的目标方块
      params: {
        range: '$vars.effectRadius',        // 引用带单位变量
        fadeIn: '$vars.fadeInTime'
      }
    }
  ]
})

// checkRes.valid 为 false 时，checkRes.errors 会列出每一条具体原因
if (!checkRes.valid) {
  console.warn('[Epiphy V7] 清单校验未通过: ' + checkRes.errors.join('; '))
}
```

> [!NOTE]
> **当前进度说明**：V7 通用基座（解析、校验、两阶段加载、原子撤销与 `EpiphyNative` 入口）已经完成，可以直接用 `validateV7Program(...)` 做清单校验；各 2D / 3D / 音频子模块的运行期执行器会在后续迭代逐步挂接。在某个能力的执行器挂接完成前，调用 `loadV7Programs(...)` 会明确返回 `EXECUTOR_NOT_REGISTERED`，不会假装成功然后静默吞掉步骤。

---

## 主要子系统做了哪些防护

- **存档与外置数据 (`epiphy-core`)**：
  - 写文件采用“写 `.tmp` -> 刷盘 -> 原子替换”，主文件损坏时自动从 `.bak` 恢复；主备同时损坏则改名隔离并上锁拒写，避免默认值覆盖现场。
  - 复制存档启动时会自动识别并在 `epiphy-data/` 下分叉独立目录；权限类配置严禁放进 `saves/<world>/` 内部，防止通过回档绕过权限撤销。
  - 游戏内模组列表点击【配置】即可打开统一设置页，自动按已安装模块显示对应分区，并可一键导出带运行环境五元组的渲染性能报告（`epiphy-data/logs/render-perf-report.md`）。
- **2D 界面与富文本 (`epiphy-surface2d`)**：
  - 同一渲染帧内对相同字形捕获去重并按字体纹理页分桶提交，跨帧刷新以跟随动态图集重排；支持 4 档描边质量与 ModernUI SDF 自动适配。
  - 容器背景/前景和普通界面通过 Forge 原生事件挂载（并在前景层自动还原为屏幕坐标，和背景层保持一致），仅单个槽位保留轻量 Mixin；GUI 贴图替换按界面实例隔离，关闭即清理。
- **3D 物品与世界特效 (`epiphy-fx3d`)**：
  - 物品 3D 渲染提供最多 4 层可重入局部缓冲槽，嵌套物品渲染也不会互相提前刷出或打断背包槽位合批；`RenderType` 缓存带 LRU 上限（256），支持向脚本开放受控的声明式材质预设注册（不暴露裸 GL 回调）。
  - 世界 3D 图元内置单位圆/球壳预烘焙缓存与 64 槽线性插值螺旋，顶点格式对齐原版 `NEW_ENTITY`，兼顾原版与 Oculus / Monocle 等光影管线（详细光影分层策略见 [`docs/native-mod-migration-plan.md`](docs/native-mod-migration-plan.md) §5.4）。

---

## 环境要求与本地构建

### 运行前置
- **必需**：`Minecraft 1.20.1` · `Forge 47.2.20+` · `Kotlin for Forge 4.12.0+` · `Sinytra MixinBooster 0.1.3+`（`MixinExtras` 已内置）
- **可选软兼容**（装了自动生效，没装不影响运行）：`KubeJS 2001.6.5+` · `ModernUI` · `Curios API`

### 构建与测试（需要 JDK 17）
```bash
./gradlew check build
```

`check` 会自动跑完 5 个子模块的全部自动化校验：
1. **协议与 V7 基座测试 (`epiphy-api:test`)**：覆盖 V6 契约与别名规则、带单位数值换算、V7 两阶段加载/回滚重播、`$locals`/`$vars` 越权拦截、大小写统一与 `cost` 配额。
2. **核心鲁棒性与工程门禁 (`epiphy-core:test`)**：覆盖文件损坏恢复与分叉、缺失模块诊断、栈水位线（含空栈恢复）、服务端字节码零客户端类检查、Mixin 兼容性守卫以及文档/注释禁词检查。
3. **2D / 3D 双路径对等与回归测试 (`epiphy-surface2d:test` / `epiphy-fx3d:test`)**：用内嵌 Rhino 跑真实脚本对照原生引擎，覆盖逐字抖动、打字机切片、4 档描边、`split`/`blur` 淡出、物品 3D 指纹、材质预设、4 槽重入缓冲与螺旋插值精度。
4. **打包产物校验 (`verifyNoBundledKotlin` / `verifyModularArchitectureAndBundle` 等)**：检查未误打包 Kotlin 标准库、各模块无拆分包、同级模块无横向耦合、UTF-8 编码正确，以及单包 `epiphy-bundle` 组装完整。

---

## 作者与许可证 (Authors & License)

- **Epiphy-iLLUMs**：项目发起人、玩法设计、核心维护者；负责核心功能设计与实现、工程结构制定、模块化构思、纠错与重构方向。
- **Gemini 4 系列** / **Claude 5.5 系列**：架构协助、组件开发、纠错与优化建议。
- **DeepSeek**：吉祥物（Mascot）。

本项目源码与文档适用 **RAL 1.6（Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6）**，完整条款以 [`LICENSE.md`](LICENSE.md) 中文正式文本为准。

> [!TIP]
> **下游 KubeJS `.js` 脚本免许可证声明**  
> 由于 KubeJS 的 `.js` 脚本在整合包分发时原本就需要将明文源码直接下载到玩家的电脑上，因此**基于 KubeJS 和 Epiphy 组件编写的下游 `.js` 脚本无需声明许可证**。
