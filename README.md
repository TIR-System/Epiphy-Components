# Epiphy

**Minecraft 1.20.1 · Forge**　[English](README_EN.md)　·　[下载与版本说明](https://github.com/TIR-System/Epiphy-Components/releases)

想给第一次进城的玩家显示地名，让传送门泛起光环，或让钟声随着距离渐渐变轻？Epiphy 可以把这些效果加进你的整合包。服主也可以用它分批替换方块、放置结构。

![四类功能示意图，从左到右为屏幕横幅、粒子轨迹、方块声源和结构放置](docs/epiphy-overview.svg)

[安装](#安装) · [做第一条横幅](#做第一条横幅) · [常用指令](#常用指令) · [开发与扩展](#开发与扩展) · [贡献与反馈](#贡献与反馈) · [许可证](#作者与许可证)

## 安装

第一次使用，建议选 **文件名以 `-bundle.jar` 结尾的聚合包**。它包含全部功能模块，也包含下面要用的 Studio。

1. 准备 **Minecraft 1.20.1** 和 **Forge 47.2.20 或更高版本**。目前只支持 Forge。
2. 把 **Kotlin for Forge 4.12.0 及以上的 4.x 版**、**Sinytra MixinBooster 0.1.3+** 和 **Epiphy 聚合包**放入同一个游戏实例的 `mods/` 目录。MixinExtras 已内置。
3. 启动游戏，进入世界后按 <kbd>Num Lock</kbd>。看到 Epiphy 控制台，就可以开始了。

没有这个按键？在游戏的按键设置里搜索 Epiphy 重新绑定，或在有指令权限时输入 `/epiphy surface2d panel`。如果你用的是现成整合包，先确认包内是否已经安装了 Epiphy。

<details>
<summary><b>按需安装</b> · 我只需要部分模块，应该选哪些文件？</summary>

先选一个底座，再添加需要的模块。**聚合包与分模块方案二选一**，两个底座也只能选一个。

| 底座 | 适用场景 |
| --- | --- |
| `epiphy-<版本>-core-bus.jar` | 需要权限管理、控制总线和审计的服务器或整合包 |
| `epiphy-<版本>-core-lite.jar` | 不需要控制总线治理的精简环境 |

底座已包含对象模型运行时。独立的 `object-model.jar` 供单独使用该库的开发者选用。可选联动包括 KubeJS 2001.6.5+、ModernUI 和 Curios API。下面的横幅示例不需要它们。

</details>

## 功能概览

| 想做什么 | 需要的模块 |
| --- | --- |
| 显示任务提示、逐字字幕、物品栏标记或方块上方的悬浮面板，使用控制台和 Studio | `epiphy-surface2d` |
| 给物品增加立体图层，在世界中绘制圆环、球壳或螺旋特效 | `epiphy-fx3d` |
| 让声音跟随方块或实体，调节距离衰减，播放 WAV、OGG、MP3 或 FLAC | `epiphy-audio` |
| 在服务端分批清理流体、替换方块、勾勒地形或放置结构 | `epiphy-worldops` |

## 做第一条横幅

试着在屏幕上方显示 **「欢迎来到星港」**。只想看效果的话，做到第 3 步就可以了。

1. 在控制台的 **概览** 页打开 **Studio**，或输入 `/epiphy surface2d studio`。
2. 选择 **2D HUD 与弹幕叠加层**，将操作设为 **触发推送弹幕/横幅 (push)**，把标题改成「欢迎来到星港」。
3. 在右侧画布拖动横幅，点 **1:1 实屏预览** 检查位置。按 <kbd>Esc</kbd> 回到编辑器。
4. 想在游戏里试一次？选择 **扁平指令 → 复制当前导出**，检查指令以 `/epiphy surface2d self` 开头，再粘贴到聊天框执行。需要相应权限。

离开前可在 **草稿箱** 里取一个新名字保存，例如 `starport_01`。草稿保存在游戏目录的 `epiphy-data/studio-drafts/`。同名保存会覆盖旧稿。

## 常用指令

| 我想…… | 输入 |
| --- | --- |
| 查看可用命令和参数 | `/epiphy help` |
| 打开控制台 | `/epiphy surface2d panel` |
| 直接编辑横幅 | `/epiphy surface2d studio surface2d.hud` |
| 查看正在运行的地形作业 | `/epiphy worldops list` |

> [!WARNING]
> **改动地形前请备份世界。** 取消作业会停止后续处理，已经写入的方块会保留。撤销日志只存于内存，容量有限，重启后会清空。中途取消或区块未加载时，可能无法完整恢复。点击帮助中的“全部取消”示例也可能直接执行。

## 兼容性与生命周期

**用 KubeJS 调用原生 Epiphy 仍受长期支持。** 已停止维护的是完全由脚本实现的旧版（`legacy-kubejs` 分支，标签 `v6.3.0-kubejs-eol`）。新旧实现不能共存，降级后数据可能无法读取。升级或试用 Alpha、Nightly 前，请备份世界和 `epiphy-data/`。

<details>
<summary>如何选择稳定版、候选版和测试版？</summary>

### 发版渠道一览（详见 [`CONTRIBUTING.md`](CONTRIBUTING.md)）

| 发版渠道 | 版本 / Tag 形态 | 适用对象与兼容预期 |
| :--- | :--- | :--- |
| **稳定版 (`Release` / `Stable`)** | `X.Y.Z` / `vX.Y.Z` | 面向普通玩家、公开整合包与生产服务器；通过全量门禁与核心路径实机核验，稳定面契约向后兼容 |
| **发布候选版 (`RC` / `Pre-release`)** | `X.Y.Z-rc.N` | 面向准备升级的整合包作者与最终核验者；特性已冻结，仅修严重缺陷 |
| **公测版 (`Beta`)** | `X.Y.Z-beta.N` | 面向尝鲜整合包作者与协助测试的玩家；大阶段核心功能已成型并过自动化门禁，实验面可按反馈调整 |
| **早期内测版 (`Alpha`)** | `X.Y.Z-alpha.N` | 面向开发者与早期内测者；经节点筛选与基础冒烟，**比 `Nightly Build` 稍安全**，无向后兼容承诺，使用前请备份 |
| **每日构建 (`Nightly Build`)** | `X.Y.Z-nightly.<日期>.<sha>` | 面向核心开发者与高阶测试者；随 `main` 主干自动产出，**无稳定性、兼容性与数据可读承诺**，使用前务必备份存档与 `epiphy-data/` |

</details>

---

## 开发与扩展

想让横幅在玩家进城时自动出现？先在 Studio 里设计效果，再用 KubeJS 或自己的模组决定何时触发。数据包也可以用 V7 JSON 描述效果。

[模块细节](#模块细节) · [V7 声明式 API](#v7-声明式-api) · [KubeJS 示例](#示例-2kubejs-脚本长期受支持) · [EOM 手册](docs/eom-guide-and-examples.md) · [架构拓扑](#架构一览) · [构建](#构建与自动化门禁)

### 模块细节

<details>
<summary>展开渲染、音频、存储、权限与脚本网关的技术说明</summary>

| 领域 | 提供的能力 | 所在模块 |
| :--- | :--- | :--- |
| **2D 平面与界面** | 屏幕弹幕与自定义面板、逐字富文本动效（含可选 ModernUI SDF 描边）、物理分辨率离屏 FBO 合成、容器槽位叠加、世界悬浮平面交互，以及 `Num Lock` 呼出的交互式控制台与 Studio 导出台 | `epiphy-surface2d` |
| **3D 物品与空间特效** | 不依赖 `CodeChickenLib` 的物品 3D 图层（支持自定义材质、着色器与程序化网格）、世界空间圆环/球壳/螺旋等批量图元，兼容原版与常见光影管线 | `epiphy-fx3d` |
| **空间音频** | 服务端声场调度、方块/实体锚点与球簇合并、外置 WAV/OGG/MP3/FLAC 流式解码与 3D OpenAL 控制、原版音乐避让、`audio.field@1` 执行器与 `/epiphy audio` | `epiphy-audio` |
| **服务端空间改造** | 纯服务端、零 Mixin、零反射的分帧空间批处理（流体剥离、加权替换、贴地轮廓、弹坑开挖、`.nbt` 结构分帧放置与写前撤销回滚）、`world.ops@1` 执行器与 `/epiphy worldops` | `epiphy-worldops` |
| **存储、资产与诊断** | 存档外原子 JSON 存储与复制存档分叉、`shared-assets/` 内容寻址资产下放、全服唯一方块追踪底座、异步限频日志、数据包 V7 自动加载与性能报告 | `epiphy-core` |
| **治理与扩展** | 控制总线与三态权限阀（`/epiphy` 指令中心）、V7 声明式协议、纯 Java 17 零前置 EOM 受管对象模型、外部 Mixin 五级归源与零类加载宿主共存图 | `epiphy-bus` · `epiphy-object-model` · `epiphy-api` |
| **KubeJS 调用联动（长期受支持）** | 安装 KubeJS 时自动暴露受控网关 `EpiphyNative`、`EpiphyMath`、`EpiphyControlBus` 及各模块纯数据门面（无 KubeJS 时不启用）；通过 KubeJS 调用原生 Mod 功能为长期受支持用法，欢迎贡献与反馈 | `epiphy-core` · `epiphy-bus` 的 `compat` 源集 |

原生模组使用 Kotlin 2.2.21 和 Java 17。各模块分别维护 `assets/<modid>/lang/{en_us,zh_cn}.json`，由 `BusTextCatalog` 汇总。声明式协议使用 `dev.epiphy.api.v7.*`，旧版 [PROTO v6](docs/archive/proto_v6_schema.json) 仅供查阅，没有内置转换器。

</details>

## V7 声明式 API

V7 把 2D、3D、音频、服务端空间批处理与对象模型的声明方式收敛到同一套规则：模组里调用 **Kotlin / Java 强类型 API**，整合包侧直接编写**原版数据包 JSON** 或在 **KubeJS 脚本**中传入普通配置对象，三者进入同一条静态校验与两阶段加载管线。

| 设计规则 | 对使用者意味着什么 |
| :--- | :--- |
| **值自带单位** | 距离写 `"30 block"` / `"12 px@64"`，时间写 `"20 tick"` / `"1000 ms"`，角速度写 `"90 deg/s"`，颜色写 `"#E89B24"`；同维度自动换算，把时间填进距离字段会在加载期报错 |
| **按能力声明依赖** | 步骤里写明要调用的能力（如 `fx3d.item`），加载器自动推导依赖并核对已安装模块的能力主版本，不用手抄 `requires` |
| **私用与导出分开** | 清单内部复用的放 `locals`（`$locals.*`）；共享给其他清单的放 `define`（强制 `<owner>:` 命名空间，禁止跨所有者覆盖，按清单整批撤销） |
| **静态绑定与运行期触发分开** | 给物品绑图层、给方块绑声场加载后立即生效；弹幕、世界特效等加载时只登记模板，等事件触发再执行 |
| **结果归预设，机制归能力** | 例如“三正交面片星芒”是通用能力 `fx3d.point_instance` 的一个预设，不单独做成能力 |

### 加载入口与热重载

V7 清单支持三种长期受支持的官方入口，共用同一套静态校验与执行器派发管线：
1. **原版数据包自动加载**：将 `.json` 清单放入 `data/<namespace>/epiphy_v7/<file>.json`，随世界加载与 `/reload` 自动校验并热更新，无需额外脚本胶水；
2. **KubeJS 脚本网关（长期受支持 · 欢迎贡献与反馈）**：`core-bus` 与 `core-lite` 下均可通过 `EpiphyNative.submitV7Program(...)` 或幂等热更新接口 `EpiphyNative.upsertV7Program(...)`（`core-bus` 亦可走 `EpiphyControlBus.upsertV7(...)`）提交清单，适配 `/kubejs reload` 重复重载而不触发 `programId` 冲突；
3. **Kotlin / Java 强类型 API**：通过 `V7Program.create(...)` 构建并调用 `loadBatch` / `upsertBatch` / `reloadAll`。

### 能力执行器一览

下表区分可直接执行的操作和供其他操作引用的预设。分模块安装时，请确认所需模块已经加载。缺少执行器时，清单加载会返回 `EXECUTOR_NOT_REGISTERED`。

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
<summary>展开 Kotlin 示例 · 创建、加载、触发与撤销</summary>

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

### 示例 2：KubeJS 脚本（长期受支持）

<details>
<summary>展开 KubeJS 示例 · 查询能力与预演清单</summary>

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

> 同构 JSON 清单亦可直接放入原版数据包 `data/<namespace>/epiphy_v7/<file>.json`，随 `/reload` 自动加载与热更新。

> [!TIP]
> **语义分层提醒**：
> - **能力状态 ≠ 直取许可**：`checkCapability(...) == 'AVAILABLE'` 仅表示模块与执行器在位；在 `core-bus` 底座（含默认聚合包 `bundle`）下，`EpiphyNative.get*` 默认返回 `null`、`require*` 直接抛出 `SecurityException`，需通过 `EpiphyNative.submitV7Program(...)` / `upsertV7Program(...)`（`core-lite` 与 `core-bus` 均可用）或 `EpiphyControlBus.upsertV7(...)` 提交（仅本地开发排错可加 `-Depiphy.devMode=true`，或用 `EpiphyNative.isDirectEngineAccessAllowed()` 预判）。
> - **静态预演 ≠ 运行期加载**：`validateV7Program(...)` 只校验清单语法与量纲契约（即便目标能力执行器尚未挂接也可通过）；实际调用 `loadV7Programs(...)` / `upsertV7Programs(...)` 时才会校验执行器挂接状态与总线权限阀。

### `/epiphy` 指令中心与交互式控制台

- **统一指令入口**：基于 `V7FlatSpecParser` 提供无包裹扁平语法与实时 Tab 补全，覆盖 `/epiphy help`、`auth`（三态权限与细粒度 `AUTHORIZED` 授权）、`debug`（含 `log` 与 `renderperf`）、`surface2d`（别名 `danmaku`）、`fx3d`、`audio` 与 `worldops`（`purge` / `sweep` / `replace` / `contour` / `carve` / `structure` / `undo` / `cancel` / `list` / `status`）。
- **交互式控制台与拓扑图**：默认按 `Num Lock` 或执行 `/epiphy surface2d panel` 呼出 `EpiphyControlPanelScreen`（各模组配置按钮自动升级至此入口）。内置 EOM 受管注入链与 Mixin 宿主共存图，支持五级 Mod 归源、零类加载 ASM 方法检视、节点拖拽/隐藏恢复与检视器展开。

**Studio 支持哪些格式？**

装齐模块后，独立编辑器 `EpiphyStudioScreen` 提供八类目标。用拾色器、方块或物品选择器、音频浏览器和拖拽画布调整参数。部分三维视图是简化示意，实际效果请在游戏里确认。

| 目标 | 使用时注意 |
| --- | --- |
| `surface2d.hud`、`surface2d.block` | 可用格式随操作变化，方块绑定没有对应的扁平指令 |
| `fx3d.world`、`fx3d.point_instance`、`fx3d.item` | 点实例通过预设定义，由世界特效引用 |
| `audio.field` | 导出位置音频后复核维度与坐标，不同格式使用的位置基准不同 |
| `world.ops` | 执行前检查操作类型和范围，导入可能丢失部分参数 |
| `object_model` | 可导出 V7 步骤和 KubeJS 片段 |

导出区可提供 V7 JSON、`define` 预设、扁平指令或 KubeJS 片段。**能导出的内容未必能原样导回**，继续编辑请保留草稿。故障隔离时不能保存草稿或启动运行期预览。

---

## EOM：受管对象模型与 Mixin 治理

**Epiphyllum oxypetalum [昙]**（工程名 **Epiphy Object Model / EOM**）是建立在 Mixin 与 MixinExtras 之上的一层治理与组合机制。它不替换 Mixin 语法，而是给每个注入点加上身份、冲突规则和故障开关，并提供一套只在加载期求值的对象模型。

### 它解决什么问题

| 原生 Mixin 的常见痛点 | EOM 的做法 |
| :--- | :--- |
| 多个模块改同一处时，只能靠整数 `priority` 同时决定“谁赢”和“谁先跑” | **准入仲裁与执行顺序分离**：先按主权、侵入度、仲裁权重决定谁能进入，再按显式 `before` / `after` 拓扑决定执行顺序 |
| 某个注入方法反复抛异常会拖垮整个功能 | **方法级熔断**：每个注入方法有独立开关槽与故障计数，连续失败达到阈值后只关掉这一个方法；成对钩子可用 `faultGroup` 共进退 |
| 出问题后无法在运行期关掉某个补丁 | **运行期撤销**：控制总线可按节点或按模块撤销，下一次进入方法时即生效，不需要卸载字节码 |
| 不知道谁改了什么、为什么没生效 | **决策树导出**：`/epiphy debug` 或 `getEomDecisionTrees()` 列出每个注入点的准入结果与淘汰原因 |
| 下游想改写上游预设、复用上游配置，只能复制粘贴 | **冷路径对象模型**：预设重定向、注入点重定义、跨模块字段多继承、对象间关系改写，在加载/重载时编译展平 |

### 能做什么

- **拼入与改写**：默认 `COMPOSABLE` 作用域，允许下游模块在上游注入点叠加行为；上游可用 `sealedSlots` 封存关键槽位，或显式声明 `ISOLATED` 排他。
- **拦截与替换**：完整支持 `@Inject`、`@WrapMethod`、`@WrapOperation`、`@WrapWithCondition`、`@Modify*`；节点被撤销或熔断时自动回退到原版行为（例如 `@WrapOperation` 直通原调用，`@WrapWithCondition` 返回 `true`）。
- **故障策略可选**：普通钩子默认吞掉异常并回退；涉及矩阵栈或取消逻辑的钩子可用 `RECORD_AND_RETHROW`，计数熔断的同时把异常继续抛出，避免状态失衡被掩盖。
- **重定向上游预设**：声明 `domain:旧预设->新预设` 后，`PresetRegistry` 解析时自动跳转，撤销后恢复。
- **冷路径多继承与关系改写**：对象可声明多个父对象并合并字段（支持跨注入点查找）；也可增删、替换父对象或添加有类型的连接边。
- **非线性拓扑调用**：在 V7 `object_model@1` 分派路径中，多个分支可归入同一 `mergeGroup`，全部完成后由归约函数汇总结果。

### 最小示例：受管 Mixin

<details>
<summary>展开 Java 示例 · 声明受管注入点</summary>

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

下图展示带控制总线的安装方式。实线表示请求流向，虚线表示模块依赖与协作。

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

运行期请求自上而下经过控制总线审批；编译期同级功能模块之间及对 `epiphy-bus` 保持零横向依赖，`epiphy-object-model` 对仓库内其他子工程零依赖，因此功能模块可以分开安装，也能在 `core-bus` 与 `core-lite` 上零分叉运行。完整的五层职责、三类受控连接与故障隔离机制见 [控制总线架构规范](docs/control-bus-architecture-proposal.md)。

<details>
<summary><b>仓库目录结构</b></summary>

```text
.
├── epiphy-api/            # 薄契约层：V7 基座与量纲、V7CanonicalExporter、通用 GUI 纯基座 SPI (panel.*)、ControlBusSpi 与 BusTextCatalog、DirectCoreWindow、EomGovernanceBridge
├── epiphy-object-model/   # 独立纯 Java 17 零前置 EOM 库：EOM 声明模型、五档准入仲裁、Kahn DAG 拓扑、跨环境检视快照 (inspect.*)、@V7Envelope 注解处理器与字节码织入器
├── epiphy-core/           # 核心基础设施（modId: epiphy）；与对象模型编译核合并即为 core-lite 底座
│   ├── src/main/          #   原子存储、数据管理、异步日志、配置中心、CoreEomPanelContributors、遥测、着色器、全服唯一 NativeBlockTrackerService、内核认领与握手隔离
│   └── src/compat/        #   KubeJS 调用网关 EpiphyNative 与 EpiphyMath（含 ScriptDataNormalizer，长期受支持）
├── epiphy-bus/            # 控制总线；打包期与 core + object-model 合并为 core-bus 底座
│   ├── src/main/          #   GovernedControlBus、三态权限阀与撤销墓碑、IMixinConfig 外部 Mixin 反向审计与 BusMixinPanelContributor
│   └── src/compat/        #   KubeJS 调用网关 EpiphyControlBus（长期受支持）
├── epiphy-surface2d/      # 2D 功能模块（modId: epiphy_surface2d）：文字合批、FBO 合成、受管界面 Mixin、纯基座控制面板 (EpiphyControlPanelScreen / SmoothVectorRenderer / ScissorStack) 与世界平面交互
├── epiphy-fx3d/           # 3D 功能模块（modId: epiphy_fx3d）：物品 3D 引擎、fx3d.item / fx3d.world 执行器、程序化网格、世界批量图元
├── epiphy-audio/          # 空间音频模块（modId: epiphy_audio）：服务端声场调度与球簇合并、客户端 3D OpenAL 访问器与音乐避让、audio.field@1 执行器与 /epiphy audio
├── epiphy-worldops/       # 纯服务端空间改造模块（modId: epiphy_worldops，零 Mixin / 零客户端类 / 零反射）：分帧流体剥离、加权替换、贴地轮廓、开坑、.nbt 分帧结构放置、写前撤销回滚、world.ops@1 执行器与 /epiphy worldops
├── epiphy-bundle/         # 聚合构建：产出 bundle（含 core-bus + surface2d + fx3d + audio + worldops）、core-bus、core-lite 与独立 object-model Jar
├── kubejs/                # 留存 KubeJS 脚本（基础 bug 修复、创造模式栏、纯数据配方与下游示例）
└── docs/                  # 架构规范、EOM 手册、下一阶段演进总纲、2D GUI 接管规划与历史归档 (archive/)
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
   - **`EpiphyConfig` 与控制台升级**：未安装 `epiphy-surface2d` 时由 `EpiphyConfigScreen` 聚合设置分区；安装后各模块均经 `EpiphyPanelHostBridge.createBestConfigScreen` 自动升级为 `EpiphyControlPanelScreen`（默认 `Num Lock` 或 `/epiphy surface2d panel` 呼出）。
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

准备 **JDK 17、Git 和 Python 3.10+**。在仓库根目录执行下方命令，Windows PowerShell 使用 `.\gradlew.bat check build`。提交前按[本地留档规程](.agents/skills/epiphy-engineering/references/commit.md)核对暂存内容。

```bash
./gradlew check build
```

`check` 会运行全部 9 个子模块的测试与产物门禁：

| 门禁 | 主要检查内容 |
| :--- | :--- |
| `epiphy-api:test` | V7 基座契约（量纲、两阶段加载与回滚、执行器缺失拦截、配额）、官方双别名归一化、`BusTextCatalog` 多语言拼合、`BinaryWire`、`SphereClusterMerger` 与 `WorldOpsGeometry` 原语、`object_model@1` / `world.ops@1` 能力矩阵 |
| `epiphy-object-model:test` | 纯 Java 17 零前置核：五档主权与防抢注仲裁、Kahn DAG 与 `mergeGroup` 归约、跨注入点多继承与关系改写、`@V7Envelope` 注解处理器校验、方法级开关与故障策略字节码织入 |
| `epiphy-core:test` | 工程宪章守卫（案例隔离、禁用措辞、反脚本化写法、Java Mixin 生态统一、反碎片化、组件独立语言包对称与零硬编码中文）、核心零反射白名单与热路径字节码守卫、全服方块追踪回归、存储故障注入、握手隔离、Dedicated Server 字节码隔离 |
| `epiphy-bus:test` | 权限阀、撤销墓碑、单次认领、外部 Mixin 反向审计、引擎唯一绑定 |
| `epiphy-surface2d:test` · `epiphy-fx3d:test` · `epiphy-audio:test` · `epiphy-worldops:test` | 纯原生模块回归、二进制编解码、Dedicated Server / 零客户端类 / 零反射字节码隔离、`surface2d.*` / `fx3d.*` / `audio.field` / `world.ops` 执行器闭环 |
| 产物门禁 | 未打入 Kotlin 标准库、AP 服务文件未泄漏进运行期 Jar、JPMS 零拆分包、同级模块零横向耦合、Mixin `refmap` 完整、全量内部 ABI 字节码链接守卫、UTF-8 编码、聚合包与独立 `object-model` 清单有效 |

参与开发前请先阅读 [AI 协作宪章](AGENTS.md) 与 [工程宪章](.agent/rules/epiphy-engineering-charter.md)。

---

## 贡献与反馈

**不写代码也能帮忙。** 找到一条容易误解的说明、复现一个显示问题，或提供一组更清楚的中英文用词，都很有用。

- **遇到故障**　先[搜索已有问题](https://github.com/TIR-System/Epiphy-Components/issues)，再用 [Bug 反馈表](https://github.com/TIR-System/Epiphy-Components/issues/new?template=bug_report.yml)。写清版本、安装方式、复现步骤、预期和实际结果。附完整日志与控制台受管快照，多人服请附双端日志。上传前遮去个人信息和凭证。
- **想加功能或改变操作方式**　先看[下一阶段路线图](docs/next-stage-evolution-roadmap.md)和 [GUI 规划](docs/surface2d-gui-takeover-and-v7-preset-roadmap.md)，再[提交提案](https://github.com/TIR-System/Epiphy-Components/issues/new?template=feature_proposal.yml)。从一次具体操作说起，说明在哪里卡住、希望怎样完成。
- **想直接改进项目**　错字、翻译、小范围修复可直接[提交 PR](https://github.com/TIR-System/Epiphy-Components/compare)。涉及协议、架构或大范围改动，请先讨论。美术资源的署名与授权见[贡献指南](CONTRIBUTING.md)。

开发者还可参考 [PR 清单](.github/PULL_REQUEST_TEMPLATE.md)、[工程技能](.agents/skills/epiphy-engineering/SKILL.md)和[跨上下文交接指南](README-LLM.md)。

---

## 作者与许可证

- **Epiphy-iLLUMs**：项目发起人、玩法设计、核心维护者；负责核心功能设计与实现、工程结构制定、模块化构思、纠错与重构方向。
- **美术贡献者（Art Contributors）**：*单列署名栏，向本项目贡献美术资源的作者均独立署名于此（贡献授权见 [`CONTRIBUTING.md`](CONTRIBUTING.md) §6.2）。*
- **Gemini 4 系列** / **Claude 5.5 系列**：架构协助、组件开发、纠错与优化建议。
- **ChatGPT 6.3 系列**（项目署名） · OpenAI Codex 参与用户与安全审计、工程技能与门禁设计、中英文文档整理。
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
