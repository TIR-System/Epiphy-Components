# Epiphy 独立原生模组（Kotlin + Java · Phase 4）迁移工程计划书

> **归档状态 (`ARCHIVED · TAIL_CONSOLIDATED`)**：本迁移计划的主体阶段（9 个原生子工程含 `:epiphy-worldops` 落地、核心 KubeJS 过渡脚本退役）已完成；经 2026-12-07 代码核验，原计划中仍未落地或已随政策调整的三项收尾如下并已全部完成交接：  
> 1. **M4 未结项（L2/L3 条件级 GUI 接管、实机五元组性能报告）**：分别转入 [`docs/surface2d-gui-takeover-and-v7-preset-roadmap.md`](../surface2d-gui-takeover-and-v7-preset-roadmap.md) 与 [`docs/next-stage-evolution-roadmap.md`](../next-stage-evolution-roadmap.md) Stage C4；  
> 2. **§5.5.4 光影包活跃态检测与自动降级未实装**：代码当前仅检查 `ModList.isLoaded("oculus" / "iris")` 供报告标注，尚未实装 `IrisApi.isShaderPackInUse()` 探测与分层降级保护，已转入 [`docs/next-stage-evolution-roadmap.md`](../next-stage-evolution-roadmap.md) §2.4 收尾；  
> 3. **纯 KubeJS 格式功能提供版已正式 EOL（M5 旧档导入器不再规划）**：纯 KubeJS 脚本格式的功能提供版本（`legacy-kubejs` 分支，Tag `v6.3.0-kubejs-eol`）已明确 **EOL**，M5 未实现的 `kubejs_epiphy_*.json` 旧档单向导入器不再规划实现。与此同时，正文 §1.3.4 确立的「**通过 KubeJS 调用原生 Mod 暴露的 Epiphy 接口**」仍为**长期受支持、欢迎贡献与反馈**的官方用法（除非未来 KubeJS 本身不再作为新版 MC 的主流脚本工具）。  
> **历史文档状态**：Phase 4 原生化工程蓝图与 Core 优先实施计划（v1.7）  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)  
> **前置基线**：KubeJS 过渡期 `P0 ~ P3` 全量里程碑已封版并归档至远端分支 **`legacy-kubejs`**（Tag `v6.3.0-kubejs-eol`）；`main` 分支已移除旧脚本外壳并在仓库根目录直接铺开原生 Mod 工程  
> **关联文档**：[`README-LLM.md`](../../README-LLM.md) · [`docs/archive/rendering-subsystem-roadmap.md`](rendering-subsystem-roadmap.md) · [`docs/migration-ledger.md`](../migration-ledger.md)

---

## 1. 迁移总目标、职责边界、核心铁律与技术栈选型

随着 `P3-1`（`surface: 'world_plane'`）与 `P3-2`（`Epiphy3DFX` & `EpiphyItem3DRenderer`）双端闭环落地，Epiphy 在 KubeJS 原型验证阶段的全部架构探路与协议收敛均已完成。进入 **Phase 4（独立原生 Mod 阶段）** 的核心目标不是把仓库内所有 `.js` 脚本机械翻译为字节码，而是**按职责科学切分「原生引擎层」与「KubeJS 数据魔改层」，保留已验证的声明式契约与安全边界，卸除 Rhino 解释器与第三方渲染胶水限制，直接基于原版与 Forge 原生字节码及渲染管线实现**。

### 1.1 五条不可动摇的工程铁律
1. **能力导向与零案例倒灌铁律**：严格遵循 **【通过什么（底层机制）➔ 能够达成什么（通用能力）➔ 下游案例（具象应用）】**。核心引擎模块（`epiphy-core`）只提供正交原语、协议调度、渲染管线与可扩展注册表，**严禁包含任何特定整合包道具、特定武器部位概念、Boss 或测试玩法代码**（详见根目录 [`AGENTS.md`](../../AGENTS.md)）。
2. **职责得当边界（单纯合成表等数据魔改留存 KubeJS，无需移植）**：
   - **迁入原生 Mod 的范畴**：15 个通用基础底座与双端视听引擎（日志、核心存储、权限阀、调试、Bugfix、区块追踪与地形批处理、2D 平面合成、世界/物品 3D 渲染、3D 空间音频）以及依赖高频 tick 状态机或底层渲染钩子的核心机制；
   - **明确不移植、继续留在 KubeJS 的范畴**：**单纯的【合成表增删改】**（如现行 `kubejs/server_scripts/合成表-*/` 下的原版、植物魔法、神秘遗物配方脚本 `ServerEvents.recipes`）、整合包级物品/方块 Tag 微调、战利品表调整、简单静态 Tooltip 文案补充等纯数据层胶水。此类功能天然契合 KubeJS 的声明式脚本与 `/reload` 热重载工作流，硬编码进编译态 Mod 只会丧失调参灵活性并无谓引入具体内容 Mod 依赖。
3. **核心零业务第三方前置铁律（仅依赖 Forge + `Kotlin for Forge` + `MixinBooster` 现代字节码底座）**：原生 Mod 本体仅以 `Minecraft 1.20.1`、`Forge 47.2+`、官方语言加载器 **`Kotlin for Forge` (`kotlinforforge 4.12.0+`)** 与现代字节码底座 **`Sinytra MixinBooster` (`org.sinytra.mixinbooster:mixin-booster`)** 为运行前置（替代 LexForge 自带的 `Sponge Mixin 0.8.5`，对齐 1.21+ NeoForge 使用的 `Fabric Mixin` + `MixinExtras` 能力集；严禁自行 Jar-in-Jar 重复打包 `kotlin-stdlib`）。KubeJS 阶段在物品 3D 渲染中临时借用的 `CodeChickenLib` 特例将在原生 Mod 中**全部移除并自主实现**；`ModernUI`、`Curios API`、`KubeJS` 全部作为编译期 `compileOnly` + 运行期 `ModList.get().isLoaded(...)` 物理隔离的可选软兼容桥接。
4. **语义收敛与官方别名上限规范（保留至多 `2` 个官方别名）**：正式移除过渡期冻结的历史无序淘汰表（`DEPRECATED_DANMAKU_ALIASES`、`DEPRECATED_PRIORITY_ALIASES` 及早期十余种混杂枚举），全模块统一执行 **「1 个主标准名 + 至多 2 个显式官方别名（合计至多 3 个高频名称）」** 规范——所有官方别名均在 API/DSL/JSON 入口单点归一化为主标准名，内部管线与网络二进制帧零别名。
5. **开源源码优先与反编译边界铁律（GitHub 源码优先，反编译/反混淆仅用于闭源 Mod）**：在调研第三方 Mod 机制、编写软兼容桥接（`epiphy-compat`）或定位 Mixin 注入点时，**凡是目标项目可以从 GitHub 等托管平台直接获取对应版本源码的（如 `Kotlin for Forge`、`MixinBooster`、`MixinExtras`、`KubeJS`、`ModernUI`、`Curios API`、`Twilight Forest`、`Botania` 等），必须优先直接拉取或查阅其官方源码**，以准确掌握完整上下文、原始参数命名与设计意图；**反编译与反混淆工具仅用于无法获取源码的闭源 Mod**（或仅在已知源码前提下辅助核对最终打包产物的捆绑版本与编译器合成字节码），严禁放着现成开源仓库不看而直接去反编译混淆 Jar 盲猜逻辑。

### 1.2 构建与语言分工选型
| 维度 | 选型方案 | 选型依据 |
| :--- | :--- | :--- |
| **目标平台与语言加载器** | `Minecraft 1.20.1` · `Forge 47.2.x` · **`Kotlin for Forge 4.12.0+`**（内置 `neoforge` 过渡包，预留 1.21 演进边界） | 与本地实机测试端（已装 `kotlinforforge-4.12.0-all.jar`）版本一致；直接复用 KFF `4.12.0` 语言提供器内建的 **`Kotlin 2.2.21`**（`@Metadata(mv = [2, 2, 0])`）、**`kotlinx-coroutines-core 1.10.2`** 与 **`kotlinx-serialization-json 1.9.0`** |
| **JDK、Gradle 与映射** | `Java 17`（通过 Foojay Toolchain 自动解析）+ `Gradle 8.10.2`（兼容 Java 21/23 宿主 Daemon）+ `ParchmentMC 1.20.1` + `ForgeGradle [6.0,6.2)` | 编译期 Mojmap + 参数名可读，发布构建自动重映射 SRG，免去 KubeJS 阶段手动双探 `m_xxxx_` / `f_xxxx_` 的反射维护负担 |
| **Kotlin + Java 混编分工** | **Kotlin (`2.2.21`，严格对齐 KFF `4.12.0` 运行时 ABI)**：`@Mod object` 单例入口、`@Serializable` 数据模型、`ui {}`/`fx {}` 类型安全 DSL、服务端调度状态机、权限域树与 KubeJS 插件桥接<br>**Java 17**：全部 Mixin 类、OpenGL / `BufferBuilder` / VBO 紧凑字节流写入、每帧无装箱热路径矩阵运算 | `kotlin("plugin.serialization")` 编译器插件版本必须与 KFF `4.12.0` 内置的 `kotlinx-serialization 1.9.0`（Kotlin `2.2.21` 代际）严格一致，防止 `@Serializable` 合成体在运行期发生 `IncompatibleClassChangeError` / `NoSuchMethodError`；同时利用 Java 17 编写底层紧凑数组热路径与 Mixin 类以避免隐式装箱 |
| **字节码注入** | **`Sinytra MixinBooster` (`Fabric Mixin 0.15+`)** + **`MixinExtras` (`jarJar`)** | 替换 LexForge 自带的旧版 `Sponge Mixin 0.8.5`，支持接口注入、构造器 `super()` 前注入、匿名内部类修复及 `@WrapOperation` / `@Local` / `@Share`，便于未来向 1.21+ NeoForge 迁移 |

### 1.3 生命周期切换、兼容性契约与加载器支持声明 (EOL & Compatibility Policy)
1. **无共存期、纯 KubeJS 脚本版直接进入 EOL**：
   - 原生 Mod 正式发布后，**不会设立双版本共存期**，原有的 KubeJS 纯脚本组件版本也**不会提供 Maintenance LTS（长期维护支持）**，将直接进入生命周期结束（**EOL, End of Life**），官方维护随即终止。
2. **单向数据迁移、不保证降级回退可读（玩家须自行备份）**：
   - 数据迁移仅保障从 KubeJS 版向原生 Mod 版的单向升级；**官方不保证从新版原生 Mod 降级回旧版 KubeJS 脚本时存档与外置数据仍完整可读**。KubeJS 纯脚本版的生命周期即将结束，玩家与服主在升级或切换前应自行完整备份存档与数据。
3. **破坏性改动当断则断原则（上游不背无底线兼容债）**：
   - 鉴于架构演进与控制总线收口存在明确的破坏性变更，**功能提供方不为旧式调用习惯无底线兜底**；已实现原生化的脚本组件直接从 `main` 删除，不再在控制总线中伪造已退役脚本的兼容壳；留存脚本应当主动升级改用 V7 统一声明语法与现代总线接口。
   - **功能模块独立 Mixin 安全兜底规范**：内部 **`Epiphyllum oxypetalum` [昙]（`Epiphy Object Model` / `EOM`，对应独立纯 Java 17 零前置子模块 `epiphy-object-model` 与 V7 能力 `object_model@1`）** 内核落地后，`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio` 等功能模块凡引入独立 Mixin，均须接入 `EomMixinPluginBase`；行为注入类须注册为 `EOM` 受管单元（默认 `COMPOSABLE` 作用域，支持 `sealedSlots` 或显式 `ISOLATED`）并绑定连续异常熔断摘除，纯 `@Accessor` 接口显式列于 `.mixins.json`。
4. **KubeJS 脚本调用原生 Mod 接口的定位、兼容性与许可证豁免**：
   - **官方推荐并广泛支持的脚本模式**：通过 KubeJS 脚本直接调用 Mod 形式的 Epiphy 组件所暴露的接口（见 §6.3 `EpiphyKubeJSPlugin`）完全可行。如果下游整合包或开发者仍需要以脚本形式编排功能，**官方依然推荐这种「KubeJS 调原生 Mod 接口」模式，并将对此提供广泛支持**。
   - **旧有 KubeJS 脚本的运行预期**：在 Mod 化之后，原有的 KubeJS 调用脚本仍能够通过同样的调用方式拿到**行为类似**的功能；但由于底层接口本身已整体升级且未来还会持续迭代，旧脚本在未适配情况下直接调用出现细微行为差异或 Bug 属于**预期行为**。
   - **下游 JS 脚本无需声明许可证**：由于 KubeJS 的 `.js` 脚本在整合包分发与运行中原本就需要将明文源码直接下载到玩家的电脑上（天然满足源码可见性），**下游基于 KubeJS 和 Epiphy 组件编写的 `.js` 脚本无需额外声明许可证**。
5. **加载器支持范围（暂不推出 Fabric 版）**：
   - 原生 Mod 当前仅面向 **Minecraft Forge 1.20.1**（并为后续 NeoForge 预留演进路径），**暂时不会推出 Fabric 版本**。

### 1.4 仓库根目录铺开、「先做稳 Core 与阻塞原语、再改脚本绑 Core」实施准则
底层核心的鲁棒性直接决定整个项目的长期可维护性与扩展性。因此工程实施严格拒绝“急于合并吞并 KubeJS 业务脚本”，按以下节奏稳扎稳打推进：

1. **`legacy-kubejs` 封存与 `main` 根目录铺开**：
   - 纯 KubeJS 封版快照永久冻结于远端分支 **`legacy-kubejs`**（Tag `v6.3.0-kubejs-eol`）；
   - **`main` 分支已删去旧脚本与 Node 测试外壳，直接在仓库根目录铺开原生 Gradle 模组工程**（`epiphy-api`、`epiphy-core`、`epiphy-showcase`）。
2. **第一阶段核心重心：先把 `Core` 鲁棒底座与原 KubeJS 硬性阻塞项彻底做扎实（不急着合并业务脚本）**：
   - **高鲁棒服务端基础设施底座**：在 `epiphy-core` 率先锤炼 `AtomicJsonStore<T>`（fsync + `.tmp` 原子替换 + `.bak` 校验自愈 + 双坏隔离与 `corruptLocked` 防覆写锁）、`EpiphyDataManager`（`WindowsPath` 规范化与复制存档路径变更自动分叉）、`EpiphyLogEngine`（有界异步写盘、滑动窗口限频折叠、世界日志动态切换）与 `EpiphyDebugHub`（提供者异常隔离与零分配环形纳秒采样器 `RollingNanoSampler`），全量配套故障注入与字节码隔离 JUnit 测试；
   - **提前攻克原 KubeJS 阶段的硬性阻塞原语**：在 `Core` 阶段一并落地此前脚本层难以直接实现的底层能力——包括 **`FboCachePool` (`TextureTarget` 离屏缓存池 + 预乘 Alpha 复合)**、**`AbstractContainerScreenMixin` 四相位 `gui`/`slot` 夹心回调**、**`GuiGraphicsMixin` `innerBlit` 入口贴图重映射**、**`epiphy:ui_masked_fill` 双采样器蒙版核心着色器**、**`ItemRendererMixin` 去 CCL 原生物品 3D 挂载钩子** 以及 **`SoundEngine`/`SoundManager` 编译期 `@Accessor` 音频桥接**。
3. **第二阶段开始动脚本：将脚本中低效高危部分绑定到原生 `Core` 上**：
   - 待上述 `Core` 底座与阻塞原语验收稳固后，再开始改造实机 KubeJS 脚本——通过单一克制的顶层网关 **`EpiphyNative`**，把脚本里低效高危的部分（如解释器热循环渲染、手搓缓存池、全局 `TextureManager` 篡改、脆弱 SRG 反射、第三方 `CodeChickenLib` 依赖）逐项替换绑定到原生 `Core` 原语上；
   - 低频治理脚本（如权限阀、Bugfix、创造栏及纯数据合成表脚本）在前期无需急于吞并进编译态，待底层完全成熟后再按需演进收口。

---

## 2. 基于 `Kotlin for Forge` (`4.12.0`) 的开发模板与实现规范

经对实机环境 `kotlinforforge-4.12.0-all.jar` 的字节码与元数据逐项拆包取证：
- KFF `4.12.0` 外层为 `FMLModType: LIBRARY` 语言库，内嵌 **`kfflang-4.12.0.jar`**（`IModLanguageProvider` 语言加载器）、**`kfflib-4.12.0.jar`**（Forge Kotlin 扩展库）与 **`kffmod-4.12.0.jar`**（容器生命周期绑定）；
- 其内置运行时精确版本为：**`kotlin-stdlib 2.2.21`**（`kotlin/KotlinVersionCurrentValue.class` 的 `get()` 字节码硬编码 `new KotlinVersion(2, 2, 21)`，`META-INF/kotlin-stdlib.kotlin_module` 版本头为 `[2, 2, 0]`）、**`kotlinx-coroutines-core 1.10.2`**（`META-INF/kotlinx_coroutines_core.version`）与 **`kotlinx-serialization-json 1.9.0`**。

工程搭建必须严格遵循以下经字节码核验的 KFF `4.12.0` +纯正 Kotlin DSL 规范：

### 2.1 Gradle 构建配置模板 (`build.gradle.kts`)
- **严禁将 Kotlin 标准库或 `kotlinx-*` 打入自身模组 Jar**（否则与 KFF `MODULE_LAYER` 产生 `LinkageError`），且 **`kotlin("jvm")` 与 `kotlin("plugin.serialization")` 必须锁定为 `"2.2.21"`**：

```kotlin
plugins {
    java
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.serialization") version "2.2.21"
    id("net.minecraftforge.gradle") version "[6.0,6.2)"
    id("org.parchmentmc.librarian.forgegradle") version "1.+"
    id("org.spongepowered.mixin") version "0.7.+"
}

// 显式激活 ForgeGradle Jar-in-Jar 打包任务（用于内嵌 mixinextras-forge）
jarJar.enable()

repositories {
    maven("https://thedarkcolour.github.io/KotlinForForge/") {
        name = "Kotlin for Forge"
        content { includeGroup("thedarkcolour") }
    }
    maven("https://maven.su5ed.dev/releases") {
        name = "Su5eD (Sinytra MixinBooster)"
        content { includeGroup("org.sinytra.mixinbooster") }
    }
    maven("https://maven.fabricmc.net/") {
        name = "FabricMC (Fabric Mixin AP)"
        content { includeGroup("net.fabricmc") }
    }
    // 可选软兼容依赖仓库（KubeJS / Architectury / ModernUI / Curios）
    maven("https://maven.architectury.dev/") {
        content { includeGroup("dev.architectury") }
    }
    maven("https://maven.saps.dev/releases/") {
        content { includeGroup("dev.latvian.mods") }
    }
    maven("https://maven.izzel.io/releases/") {
        content { includeGroup("icyllis.modernui") }
    }
    maven("https://maven.theillusivec4.top/") {
        content { includeGroup("top.theillusivec4.curios") }
    }
}

dependencies {
    minecraft("net.minecraftforge:forge:1.20.1-47.2.20")

    // 1. 引入 KFF 4.12.0（自动传递编译期 Kotlin 2.2.21 stdlib / coroutines 1.10.2 / serialization 1.9.0 与 kfflib API）
    implementation("thedarkcolour:kotlinforforge:4.12.0")

    // 2. 现代 Mixin 管线（纯正 Kotlin DSL 写法）：MixinBooster + Fabric Mixin AP + MixinExtras Jar-in-Jar
    implementation("org.sinytra.mixinbooster:mixin-booster:0.1.3+1.20.1")
    annotationProcessor("net.fabricmc:sponge-mixin:0.15.3+mixin.0.8.7")

    compileOnly("io.github.llamalad7:mixinextras-common:0.4.1")
    annotationProcessor("io.github.llamalad7:mixinextras-common:0.4.1")

    implementation(fg.deobf("io.github.llamalad7:mixinextras-forge:0.4.1"))
    jarJar(group = "io.github.llamalad7", name = "mixinextras-forge", version = "[0.4.1,)") {
        jarJar.pin(this, "0.4.1")
        isTransitive = false
    }

    // 3. 可选软兼容桥接依赖（仅在 epiphy-compat 编译期可见，不作为强制运行前置）
    compileOnly(fg.deobf("dev.latvian.mods:kubejs-forge:2001.6.5-build.26"))
    compileOnly(fg.deobf("icyllis.modernui:ModernUI-Forge:1.20.1-3.9.0.4"))
    compileOnly(fg.deobf("top.theillusivec4.curios:curios-forge:5.9.1+1.20.1:api"))
}

mixin {
    add(sourceSets.main.get(), "epiphy.refmap.json")
    config("epiphy.mixins.json")
}

kotlin {
    jvmToolchain(17)
}
```

### 2.2 `META-INF/mods.toml` 加载器声明模板
必须将顶层 `modLoader` 设为 `"kotlinforforge"`（而非 `"javafml"`），否则 Forge 无法实例化 Kotlin `object` 单例主类且无法激活 `AutoKotlinEventBusSubscriber`：

```toml
modLoader = "kotlinforforge"
loaderVersion = "[4,5)"
license = "RAL-1.6"

[[mods]]
modId = "epiphy"
version = "${file.jarVersion}"
displayName = "Epiphy Core"
description = '''
Declarative 2D/3D presentation engine, spatial audio, chunk-section block tracker, and hardened server infrastructure.
'''

[[dependencies.epiphy]]
modId = "forge"
mandatory = true
versionRange = "[47.2,)"
ordering = "NONE"
side = "BOTH"

[[dependencies.epiphy]]
modId = "minecraft"
mandatory = true
versionRange = "[1.20.1,1.20.2)"
ordering = "NONE"
side = "BOTH"

[[dependencies.epiphy]]
modId = "kotlinforforge"
mandatory = true
versionRange = "[4.12.0,5)"
ordering = "AFTER"
side = "BOTH"
```

### 2.3 KFF 核心惯用法与内置工具库复用规范 (`kfflang` + `kfflib`)
1. **`@Mod object` 单例主类与安全双端分流 (`MOD_BUS` / `FORGE_BUS` / `runForDist`)**：
   - 使用 `thedarkcolour.kotlinforforge.forge.MOD_BUS`（替代 `FMLJavaModLoadingContext.get().modEventBus`）与 `FORGE_BUS`（替代 `MinecraftForge.EVENT_BUS`）；
   - **重要字节码边界**：`thedarkcolour.kotlinforforge.forge.runForDist` 是一个 **`inline` 函数**，`clientTarget` 的字节码会被直接内联进 `EpiphyMod.<init>` 方法体中。若在 `clientTarget` 内直接书写带 `@OnlyIn(Dist.CLIENT)` 参数类型的方法引用（如 `RenderLevelStageEvent` 或 `RegisterGuiOverlaysEvent` 监听器），JVM 类验证器在 Dedicated Server 上加载 `EpiphyMod` 时就会触发 `NoClassDefFoundError`！因此，`clientTarget` 内**只允许调用签名不含任何客户端专属类的静态跳板方法**（`EpiphyClientBootstrap.init(MOD_BUS, FORGE_BUS)`）：
   ```kotlin
   package dev.epiphy

   import net.minecraftforge.fml.common.Mod
   import thedarkcolour.kotlinforforge.forge.FORGE_BUS
   import thedarkcolour.kotlinforforge.forge.MOD_BUS
   import thedarkcolour.kotlinforforge.forge.runForDist

   @Mod(EpiphyMod.ID)
   object EpiphyMod {
       const val ID = "epiphy"

       init {
           EpiphyRegistries.register(MOD_BUS)
           MOD_BUS.addListener(EpiphyNetwork::onCommonSetup)
           FORGE_BUS.addListener(EpiphyServerLifecycle::onServerStarting)

           runForDist(
               clientTarget = {
                   // 仅通过无客户端参数类型的跳板入口转发，严禁在此内联块中直接引用 @OnlyIn(Dist.CLIENT) 事件类型
                   dev.epiphy.client.EpiphyClientBootstrap.init(MOD_BUS, FORGE_BUS)
               },
               serverTarget = {
                   EpiphyDedicatedServerBootstrap.init()
               }
           )
       }
   }
   ```
2. **`AutoKotlinEventBusSubscriber` 自动 `object` 事件订阅**：
   - KFF 的 `kfflang` 会自动扫描标注了 `@Mod.EventBusSubscriber(modid = EpiphyMod.ID, bus = ...)` 的 Kotlin `object` 单例，直接将其 `INSTANCE` 作为实例注册至对应事件总线——监听器函数**无需添加 `@JvmStatic`** 即可工作（注：未显式指定 `bus` 时默认注册到 `Bus.FORGE`；订阅 `RegisterShadersEvent` 等 Mod 生命周期事件时必须显式声明 `bus = Mod.EventBusSubscriber.Bus.MOD`）。
3. **`ObjectHolderDelegate` 属性委托注册 (`by DeferredRegister.registerObject`)**：
   - KFF 4.x 已移除早期 `KDeferredRegister` 包装类，改为在 `KDeferredRegisterKt` 中直接对原版 Forge `DeferredRegister<B>` 提供扩展函数 `thedarkcolour.kotlinforforge.forge.registerObject`：注册表条目可直接通过 Kotlin `by` 委托声明为强类型只读属性（如 `val STUFF_TAB by CREATIVE_TABS.registerObject("stuff") { ... }`），消除 `.get()` 样板调用。
4. **`kfflib` 向量扩展复用、自建 `inline fun PoseStack.withPose` 与 `kotlinx.serialization`**：
   - **渲染栈零泄漏内联原语（禁用 `kfflib` 自带的 `PoseStackUtilKt.use`）**：经对 `kfflib-4.12.0.jar` 内 `PoseStackUtilKt.class` 字节码反汇编核实，KFF 自带的 `PoseStack.use(Function0)` **既没有 `inline` 修饰（热路径捕获变量会分配 `Function0` 闭包），字节码 `exception_table_length` 也是 `0`（完全没有 `try / finally`，一旦内部抛异常会跳过 `popPose()` 直接导致 OpenGL 矩阵栈炸栈）**！因此在 `dev.epiphy.client.util` 中必须自建真正带 `inline` + `try / finally` 的扩展并禁用 `kfflib` 的 `PoseStack.use`：
     ```kotlin
     inline fun com.mojang.blaze3d.vertex.PoseStack.withPose(block: com.mojang.blaze3d.vertex.PoseStack.() -> Unit) {
         this.pushPose()
         try {
             this.block()
         } finally {
             this.popPose()
         }
     }
     ```
   - **向量运算扩展**：复用 `kfflib` `vectorutil`（`Vec2UtilKt` / `Vec3UtilKt` / `Vec3iUtilKt` / `Vector3fcUtilKt` / `Vector4fcUtilKt`）提供的原版 `Vec3` 与 JOML 向量加减乘除及解构扩展；
   - **零额外依赖 JSON 序列化**：直接使用 KFF `4.12.0` 已打包的 `kotlinx.serialization.json.Json`（`1.9.0`）驱动 `JsonStore<T>`（`epiphy-data/` 持久化与 `proto_v6_schema.json` 校验），零反射开销且无需引入额外 JSON 库。
5. **`EpiphyMixinPlugin` 启动期 `MixinBooster` 环境自检守卫**：
   - 由于 `MixinBooster` 属于 `ModLauncher` 早期 `ITransformationService`，在 `EpiphyMixinPlugin.onLoad` 中前置探测 `org.spongepowered.asm.mixin.FabricUtil` 类是否存在；若用户漏装 `MixinBooster.jar` 仍停留在 LexForge 残缺 `0.8.5` 环境，立即输出清晰可读的中文/英文缺失前置提示并安全中断，杜绝晦涩的字节码解析堆栈。

---

## 3. 多模块 Gradle 工程与编译期硬隔离布局

> [!NOTE]
> **历史演进快照提示**：以下 §3–§6 保留了 Phase 4 初期设计快照（含旧 `PROTO v6`、`:epiphy-showcase` 与早期单主模组布局）。现行仓库已演进为 8 个子工程（`epiphy-api`、`epiphy-object-model`、`epiphy-core`、`epiphy-bus`、`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio`、`epiphy-bundle`）并以 **V7** 为唯一声明式协议，最新结构与变更记录请以 [`README.md`](../../README.md) 及 [`docs/migration-ledger.md`](../migration-ledger.md) 为准。

为同时实现 **「纯契约秒级单测」、「核心引擎零第三方依赖编译期硬锁死」、「可选软兼容桥接单 Jar 统一 SRG/RefMap 重映射（规避 ForgeGradle 6 跨子工程合并重映射丢失问题）」**，采用如下 `epiphy-mod/` 工程结构：

```text
. (仓库根目录直接铺开 Gradle 多模块工程)
├── epiphy-api/               # 纯公共契约子工程（零 Minecraft/Forge 依赖，毫秒级 JUnit 测试）
│   └── dev.epiphy.api.*      #   PROTO v6 模型、官方双别名映射、BoundedCache、PresetRegistry、SemVer
├── epiphy-core/              # 原生核心主模组子工程（产出唯一主发行 Jar，统一执行单次 reobfJar）
│   ├── src/main/             #   [零第三方业务依赖 SourceSet：编译类路径物理不含 KubeJS / ModernUI / Curios]
│   │   ├── dev.epiphy.core.* #     EpiphyRuntime、AtomicJsonStore、EpiphyDataManager、EpiphyLogEngine、EpiphyDebugHub
│   │   ├── dev.epiphy.client.*#    FboCachePool、GuiInterceptionHooks、EpiphyCoreShaders (ui_masked_fill)、Item3DRenderHooks、NativeAudioClientAccess
│   │   └── dev.epiphy.mixin.*#     纯 Java Mixin（EpiphyMixinPlugin、AbstractContainerScreenMixin、GuiGraphicsMixin、ItemRendererMixin、Sound*Accessor）
│   └── src/compat/           #   [软兼容隔离 SourceSet：独占 compileOnly(KubeJS/ModernUI/Curios)，随主 Jar 统一重映射]
│       └── compat.kubejs.*   #     EpiphyKubeJSPlugin (kubejs.plugins.txt)：暴露单一克制的顶层网关 EpiphyNative
├── epiphy-showcase/          # 可选独立案例与附属内容子工程（不打入核心发行 Jar）
└── docs/                     # 协议 JSON Schema (proto_v6_schema.json)、架构路线图与迁移工程计划书
```

---

## 4. 现行仓库全量脚本去向：15 个通用组件 1:1 映射 & 非移植清单

### 4.1 迁入原生 Mod 的 15 个通用组件映射表
| 现行 KubeJS 组件（封版版本） | 原生目标包路径 | 核心迁移策略 | 原生化可直接裁撤的历史补偿代码 |
| :--- | :--- | :--- | :--- |
| `EpiphySpec` (`v2.8.1`) | `dev.epiphy.api.spec`<br>`dev.epiphy.core.protocol` | 转为 `@Serializable` 密封接口/数据类、网络 `FriendlyByteBuf` 编解码器、`BoundedCache<K,V>` 与全局 `PresetRegistry`（保留主名 + 至多 2 个官方别名） | 裁撤 `NativeMath` 8 常量补丁、`safeTypeOf`、`nbtToPlainJs`、`DEPRECATED_*_ALIASES` |
| `EpiphyItem3DRenderer` (`v1.1.0`) | `dev.epiphy.client.fx3d.item` | **移除 CCL 依赖原生重写**（见 §5.1）：`IClientItemExtensions` + `BEWLR` + `ItemRenderer` Mixin + 原生 GPU `VertexBuffer` (VBO) + 原版 `ShaderInstance` | 裁撤全部 `codechicken.lib.*` 反射绑定与 `CCModel`/`CCRenderState` 包装 |
| `EpiphyCreativeTab` (`v1.0.0`) | `dev.epiphy.core.registry` | Forge `DeferredRegister.create(...)` + KFF `by CREATIVE_TABS.registerObject("stuff")` 扩展委托与事件动态追加接口 | 裁撤 KubeJS `StartupEvents.modifyCreativeTab` 字符串桥接 |
| `EpiphyLog` (`v1.3.0`) | `dev.epiphy.server.log` | 基于 SLF4J + KFF 协程/`Channel` 异步写盘，维护按世界路由的 `epiphy-data/worlds/<id>/logs/*.log` 与限频折叠 | 裁撤 `ClassFilter` `JsonIO`/`FilesIO` 写盘降级分支，直接使用 Java NIO `FileChannel` |
| `EpiphyServerCore` (`v2.6.0`) | `dev.epiphy.server.core`<br>`dev.epiphy.server.storage` | 基于 `kotlinx.serialization` 实现 `JsonStore<T>`（`ATOMIC_MOVE` + `.bak` 自愈 + `corruptLocked` 隔离备份锁）与 `epiphy-data/` 世界防串档自动分叉 | 裁撤 `LinkedTreeMap` 手工递归转换、Mojmap/SRG 双路方法探测、手写 Brigadier 反射构建器（改用原生泛型 Brigadier DSL） |
| `EpiphyBlockTracker` (`v2.5.1`) | `dev.epiphy.server.world` | `LevelChunk.setBlockState` 唯一咽喉非破坏性 `@Inject`（`O(1)` 块集合命中直通火烧/活塞/机器等一切变更）+ `LevelChunkSection` Palette 直读 + 三级门控 `WorldOps` | 裁撤 KubeJS 兜底慢速逐点 `getBlock` 与后台 `verifyWindowTicks` 周期轮询抽检 |
| `EpiphyPermissionValve` (`v5.4.0`) | `dev.epiphy.bus.valve` | 随 `epiphy-bus`（控制总线）落地：完整保留三态权限树（`grant`/`revoke`/`inherit`）、`exactScopeOnly` 广播门、命令方块防篡改锁、外置 `revocations.json` 防回滚墓碑与 8 位口令 2 分钟二次确认 `namegrant`，仅管辖 Epiphy 自身接口 | 裁撤 Rhino 调用栈字符串令牌伪造防御（改用 Java/Kotlin 模块级受控令牌与强类型 `CommandSourceStack` 鉴权） |
| `EpiphyDebug` (`v1.1.0`) | `dev.epiphy.server.debug` | 原生 `DebugProvider` SPI 接口、JVM GC/堆内存与帧耗时遥测聚合、`/epiphy debug renderperf` S2C 采样控制 | 零裁剪平滑演进 |
| `EpiphyBugfix` (`v1.0.0`) | `dev.epiphy.server.bugfix` | `LivingEntityMixin.readAdditionalSaveData` 非破坏性 `@Share` + `@Inject`：在原版 `Attributes` 加载完毕后还原真实 `Health`，从加载顺序源头修复原版高血量上限重进截断问题 | 裁撤退出外置 `kubejs_epiphy_bugfix_hp.json` 文件 I/O 与进服延迟 tick 补血状态机 |
| `Epiphy2DSurface` (`v6.3.0`) | `dev.epiphy.server.surface2d` | 强类型 `SurfaceChannel` / `SurfaceSlot`、`ui {}` Kotlin DSL、`world_plane` `SavedData` 视距追踪器（基于服务端 ChunkMap 追踪集合替代全服玩家扫描） | 裁撤分组展平运行期拼写扫描（Kotlin 编译期类型检查在静态调用侧直接拦截拼写错误；仅在 JSON/KubeJS 入口保留 Schema 校验） |
| `Epiphy2DRenderer` (`v6.3.0`) | `dev.epiphy.client.surface2d` | 原生 `GuiGraphics` + GPU VBO/批处理合成器、**`TextureTarget` (FBO) 离屏缓存池**、Mixin 驱动 `gui`/`slot` 夹心、`fill.mask` 着色器、`world_plane` 3D 射线交互 | 裁撤 `PaintScreenEventJS` / `Painter` 桥接包装与 Rhino 数值拆装箱开销 |
| `Epiphy3DFXServer` (`v1.2.0`) | `dev.epiphy.server.fx3d` | 强类型空间特效调度器、`ConstraintPipeline`、`Channel`/`Slot` 增量 `patch` 与玩家层配额隔离 | 零裁剪平滑演进 |
| `Epiphy3DFX` (`v2.3.0`) | `dev.epiphy.client.fx3d.world` | 原生 `RenderLevelStageEvent` + 预烘焙几何模板 VBO（单位环/球/螺旋在 GPU 端实例化或矩阵变换）+ 自定义 Core/Post Shader 管线 | 裁撤逐帧三角函数重算顶点的解释器开销 |
| `EpiphyAudio` (`v5.8.0`) | `dev.epiphy.server.audio` | 空间声场句柄状态机、球簇合并 (`SphereMergeClusters`)、实体追踪与玩家层单向淘汰保护 | 零裁剪平滑演进 |
| `EpiphyAudioClient` (`v5.6.0`) | `dev.epiphy.client.audio` | 基于原版 `SoundEngine` / OpenAL `Channel` Accessor Mixin 的零反射 3D 声源实时坐标更新、暂停保流、温和 `minecraft:` BGM 避让与断流重连 | 裁撤 `SoundEngine` 私有字段运行期反射查找（改用编译期校验的 Mixin `@Accessor`） |

### 4.2 明确不移植、继续留在 KubeJS 层的脚本清单
| 现行脚本类别 | 代表文件 | 留存 KubeJS 的工程原因 |
| :--- | :--- | :--- |
| **单纯合成表增删改** | `kubejs/server_scripts/合成表-原版/`<br>`kubejs/server_scripts/合成表-植物魔法/`<br>`kubejs/server_scripts/合成表-神秘遗物/` | KubeJS `ServerEvents.recipes` 对跨 Mod 合成表修剪拥有最佳声明式体验与 `/reload` 热生效支持，迁入原生 Mod 无性能收益且会造成对具体玩法 Mod 的硬耦合 |
| **轻量整合包级物品归集与静态描述** | 特定整合包隐藏物品收录、纯文本 Tooltip 补充 | 属于整合包策划配置层而非底层引擎机制；保留在 KubeJS 或数据包（DataPack / ResourcePack）中便于随整合包迭代随时增删 |

---

## 5. 核心技术攻坚方案（去依赖自主实现 & 突破 KubeJS 天花板）

### 5.1 移除 `CodeChickenLib`：原生三维物品渲染管线设计
在 KubeJS 阶段，由于脚本无法覆写 Java `Item.initializeClient` 且解释器逐顶点写 `VertexConsumer` 开销较大，我们经审批临时借用了可选特例 `CodeChickenLib`（`IItemRenderer` + `CCShaderInstance` + `CCModel`）。进入原生 Mod 后，**移除全部 CCL 依赖**，采用原版/Forge 标准机制自主实现：

1. **双轨无侵入挂载机制**：
   - **自有注册物品**：在 `Item.initializeClient(Consumer<IClientItemExtensions>)` 中返回共享的 `EpiphyItemBewlr`（继承 `BlockEntityWithoutLevelRenderer`），并在模型烘焙阶段通过自定义 `IGeometryLoader` 或 `BakedModelWrapper` 将 `isCustomRenderer()` 标记为 `true`；
   - **为任意原版/第三方物品动态挂载 3D 特效**：编写纯 Java Mixin `ItemRendererMixin`，在 `ItemRenderer.render(ItemStack, ItemDisplayContext, ...)` 中对命中注册表（`IdentityHashMap<Item, ...>` 查表，未注册物品在入口读取一次 `volatile boolean` 标志后直接返回）的物品处理基底 `BakedModel` 与声明式 3D 特效图层提交。
2. **原生 `ShaderInstance` 与强类型 Uniform**：
   - 监听 `RegisterShadersEvent` 直接实例化原版 `net.minecraft.client.renderer.ShaderInstance`（如 `epiphy:ui_masked_fill` 及下游通过 `registerShader` 注册的着色器）；
   - 在着色器加载回调中一次性缓存 `Uniform` 引用，每帧直接调用 `uniform.set(...)` 免去按名称查找。
3. **原生预烘焙网格（`BakedQuadMesh` / GPU `VertexBuffer`）**：
   - 模型烘焙期（或资源重载时）按声明式图层（`surface_overlay`、`ribbon_ring`、`ribbon_helix`、`sprite_cluster` 及注册的自定义部件）在 Java 侧预先计算顶点坐标、UV 与颜色并存为紧凑基本类型数组；
   - 每帧在 Java 侧计算轨道旋转与缩放变换后写入 `VertexConsumer`（注：在未开启光影与开启 Iris 等光影扩展顶点格式缓冲时，底层 `VertexConsumer` 写入路径与驱动提交开销存在显著差异，实机耗时需按 §7.3 测量协议分别评估）。

### 5.2 解锁 Phase 2/3 受限渲染能力（Mixin + FBO + Mask Shader）
1. **`TextureTarget` (FBO) 按需离屏缓存池（`dev.epiphy.client.surface2d.fbo`）**：
   - 针对静态多行富文本弹幕与声明了 `cachePolicy = STATIC | SUBTREE_ON_PATCH` 的高复杂度 2D 复合面板（如工业遥测框、常驻 `world_plane` 告示牌），按尺寸分桶借用 `com.mojang.blaze3d.pipeline.TextureTarget`（含透明 Alpha 通道，使用预乘 Alpha 混合 `GL_ONE, GL_ONE_MINUS_SRC_ALPHA` 缓解半透明边缘发暗问题）；
   - 仅在首次创建或收到 `action: 'patch'` 触发脏标记时重绘 FBO，其余帧直接向屏幕或 3D 世界平面发射 **1 个纹理 Quad**；面板销毁后回收 FBO 并在超时清理周期释放显存。
2. **全场景 `gui` / `slot` 夹心钩子 Mixin（完结 `P2-1` & `P2-3`）**：
   - `AbstractContainerScreenMixin`：在 `renderBg` 之后、`renderSlot` 循环之前注入 `gui.bgNodes`；在 `renderSlot` 内部绘制物品模型前注入 `slot.underlayNodes`、绘制物品数量叠字后注入 `slot.overlayNodes`；在全部槽位之后注入 `gui.fgNodes`；
   - `GuiGraphicsMixin`：在 `innerBlit(ResourceLocation, ...)` 入口按绑定于当前界面的 `replaceTextures` 映射重定向纹理路径，替代直接修改全局 `TextureManager` 注册表的方式。
3. **`fill.mode = 'mask'` 双采样器蒙版着色器**：
   - 新增原生核心着色器 `epiphy:ui_masked_fill`，同时采样 `Sampler0`（基底纯色/渐变/视差图层）与 `Sampler1`（任意异形 PNG 灰度/Alpha 遮罩），单 Pass 实现斜切装甲槽、圆环进度扇区与异形裂隙窗。
4. **`world_plane` 三维射线平面求交与轻交互**：
   - 对开启 `interactive = true` 的 `world_plane`，在客户端准星射线（`Player.pick` 视线向量）与平面方程 $(P - P_0) \cdot \vec{n} = 0$ 求交，反解局部像素坐标 $(u, v)$，支持节点悬停高亮（`$hover` 内置变量）与右键点击事件回传服务端（附带服务端距离 `<= maxDistance` 与视线防穿墙二次校验）。
5. **原版与第三方 Mod HUD / Boss 血条 / GUI 的动态挟持与替换（Conditional UI Hijack）**：
   - 面向“拦截原版或其他 Mod 的血条/界面并完全替换为 Epiphy 自绘高定面板”的核心渲染器诉求，提供由轻到重的三级接管管线：
     - **L1 事件级标准接管**：通过 Forge `RenderGuiOverlayEvent.Pre`（按 `NamedGuiOverlay` ID 精准 `setCanceled(true)` 吞掉原版或第三方 HUD 层）与 `ScreenEvent.Opening`（通过 `setNewScreen` 包装或替换为自绘 `Screen`）；
     - **L2 细粒度绘制流条件接管（`@WrapOperation` / `@WrapWithCondition`）**：例如在 `BossHealthOverlay` 单条 `LerpingBossEvent` 绘制处用 `@WrapOperation` 拦截——命中已注册 Epiphy 血条规则的 Boss 时**不调用 `original.call(...)`**（直接吞掉原血条并原地驱动 `PROTO v6` + Shader/FBO 面板），未命中的普通 Boss 原样放行给原版或其他美化 Mod；
     - **L3 第三方 Mod 专属界面按需挟持（`IMixinConfigPlugin.shouldApplyMixin`）**：针对不走标准事件直接硬写渲染的第三方 Mod GUI/血条，在 `epiphy-compat` 中通过 `LoadingModList.get().getModFileById(...) != null` 动态挂载专属拦截 Mixin，装了目标 Mod 才精准接管替换，未安装时静默跳过零报错。

### 5.3 非渲染领域的 Mixin 活用与「可接管但忌写死」工程准则
借助 `MixinBooster` (`Fabric Mixin`) + `MixinExtras`，服务端与底层机制同样能以极小代码量取代脚本时代笨重的事后轮询与外置补丁，同时把**「运行期功能侵入/接管（允许且鼓励按需使用）」**与**「编译期死板字节码覆盖（禁止）」**严格区分开：

1. **推荐活用 Mixin 的三类高收益非渲染底层场景**：
   - **原版时序 / 逻辑缺陷源头修复（如 `EpiphyBugfix`）**：原版 `LivingEntity.readAdditionalSaveData` 因先调 `setHealth`（按默认 `20.0f` 截断）后读 `Attributes` 导致高生命上限重进丢失。用 `@Share` 暂存 NBT 原始 `Health` 并在 `Attributes` 读取后恢复，即可免去外置文件快照与进服延迟补血等待；
   - **补齐原版缺失的底层观察钩子（如 `EpiphyBlockTracker`）**：在 `LevelChunk.setBlockState` 尾部挂载观察钩子（前置空集布尔判断快速返回），统一感知玩家、活塞、流体、爆炸与第三方模组机器触发的方块变更，减少后台定时轮询需求；
   - **接口注入（Duck Interface）内联状态挂载**：通过 `MixinBooster` 支持的接口注入在 `ServerPlayer` / `LevelChunk` 上直接挂载私有瞬态引用，免去高频热路径上的 `Map<UUID, ...>` 哈希查找。
2. **Mixin 选型三原则（Forge 钩子优先 · `MixinExtras` 按优选用 · 高危语法极度克制）**：
   - **可用 Forge 钩子则不用 Mixin**：凡可通过 Forge 原生事件或扩展接口直接实现、性能无区别且写法同样优雅的场景，直接使用 Forge 钩子；
   - **按优选用 `MixinExtras` 语法**：可以使用 `MixinExtras`，当它提供的方法（如 `@WrapOperation`、`@WrapWithCondition`、`@ModifyExpressionValue`、`@ModifyReturnValue`、`@WrapMethod`、`@Share`、`@Local` 等）在具体场景下确实比传统 Mixin 写法更好时选用；
   - **严控危险语法**：尽可能保证与其他 Mod 的兼容性；只有确认**修改的部分绝大多数 Mod 不会触碰**、且**技术上必须如此**的不情愿情况下，才使用高冲突风险的排他语法（如 `@Overwrite`、硬 `@Redirect`），并在注释中记录原因与边界。

### 5.4 光影管线兼容分层策略（Oculus / Iris 及其分支）
针对 Minecraft 1.20.1 下的 Oculus 1.7.x、Monocle 等 Iris 衍生分支，按渲染对象是否依赖世界深度遮挡，采取**「2D / 透视独立于光影管线 + 3D 深度内容挂入光影管线自适应降级」**的分层架构：

1. **路线 A：独立于光影管线（不依赖世界深度缓冲）**
   - **适用对象**：2D HUD、Screen、GUI 夹心、屏幕弹幕、离屏 FBO 面板，以及明确声明 `seeThrough = true` 的透视世界标注。
   - **机制**：运行在光影 `Final` 合成之后的正交/后置阶段，完全脱离光影的 GBuffer 与色调/泛光后处理，自定义核心着色器（如 `epiphy:ui_masked_fill`）与 FBO 缓存保持全功能运行。
2. **路线 B：检测光影开启时挂入光影管线或屏蔽不兼容实现（依赖世界深度遮挡）**
   - **无硬依赖软探测**：通过可选 `compat` SPI（类似 ModernUI 适配层）仅调用公开稳定的 `net.irisshaders.iris.api.v0.IrisApi.getInstance().isShaderPackInUse()`，不侵入任何 Oculus 分支的私有内部类；未安装光影模组时直接短路返回 `false`。
   - **3D 世界特效与手持 3D 图层（`epiphy-fx3d`）**：无光影时运行完整原生路径；检测到光影包激活时，自动绕过自定义 JSON Core Shader，改用 Oculus 明确识别的标准 `DefaultVertexFormat.NEW_ENTITY` 通道（如 `entityTranslucentEmissive` 等），以获得正确的地形/实体深度遮挡与光影融入。
   - **受控声明式 Material 降级策略**：在 `registerMaterial(id, spec)` 中预留 `shaderPackFallback`（`"emissive" | "translucent" | "additive" | "hide"`）字段，允许强依赖特定自定义 Shader 的特效在光影开启时自动切换标准通道或选择 `"hide"` 屏蔽自身。
   - **世界空间 2D 平面（`WorldPlane`）FBO 保护**：光影开启时自动跳过世界平面的离屏 FBO 烘焙走直通绘制（或严格保存并恢复切换前的 `GL_DRAW_FRAMEBUFFER_BINDING` / `GL_READ_FRAMEBUFFER_BINDING` 与 viewport），防止硬切回 `mainRenderTarget` 中断光影 GBuffer pass。

### 5.5 声明式协议演进（V7）、3D 编译器迁入与现存架构收口清单

本节汇总当前已确认的协议设计原则、3D 声明式编译器原生化规划及现存代码待收口项，作为下一阶段动手实施的前置基准。

#### 1. 工程宪章强化原则（已同步写入 `.agent/rules/epiphy-engineering-charter.md` §1.1）
- **能力归原语，结果归预设**：具体视觉或玩法效果（例如“三正交面片星芒/光点”）应作为底层通用能力（如“锚点几何实例化”）的预设参数提供，而不作为能力主体本身来命名和设计模块。
- **高语义密度与克制抽象并重**：在提升表达密度的同时严控抽象层级，避免过度抽象化导致概念晦涩或维护成本上升。

#### 2. V7 协议定位与硬约束（面向开发者为 API，面向引擎为纯数据 IR）
- **双形态同构（API 前端 + 纯数据 IR 内核）**：
  - 面向创作者与下游 Mod/脚本时，V7 以**原生强类型 API / 语法糖**形态提供（便于阅读、补全与组合，不强迫在代码中手写笨重 JSON）；
  - 面向引擎入口、网络传输与未来 DataPack 加载时，API 产出**不可信边界可校验的纯数据 IR（Program Manifest）**，统一经过静态 Schema 校验、数值有限性/越界钳制与配额审查。
- **两层版本归属与匹配语义**：
  - **模块发行版本（内部）**：由各子模组在 `mods.toml` 与注册表内自主申报，**不泄漏到 V7 声明语法中**，使用者无需判断模组版本号；
  - **文档格式版本（`format: 7`）与能力契约主版本（精确匹配）**：能力契约仅使用单一正整数主版本（同主版本内仅向后兼容扩充）；`format: 7` 为各能力绑定默认契约版本，仅在需要显式指定版本时在调用处写作 `<capability>@<major>`（提供方可同时声明支持多个主版本以承载过渡期）。
- **消除 `requires` 与 `run[].on` 冗余**：
  - 不单独手抄 `requires` 依赖头，由加载器在 Phase 1 自动扫描 `run[].on` 与 `define` 汇总依赖集合并集中报错（缺失模组或能力主版本不兼容）。
- **作用域隔离、冲突策略与两阶段加载**：
  - 清单强制声明唯一所有者 `owner`；
  - `locals` 仅限本清单内部通过 `$locals.<key>` 引用，**严禁被 `define` 引用**（防止全局导出逃逸引用文件私有项）；
  - `define` 写入上游全局注册表时强制带 `<owner>:` 命名空间前缀，跨 `owner` 覆写一律拒绝，同 `owner` 默认 `reject`（热重载允许显式 `onConflict: 'replace'`），所有导出项绑定 `sourceProgramId` 并在卸载/重载时整批原子撤销；
  - 严格执行两阶段加载：**Phase 1（Collect & Define）**全量校验依赖、检测冲突并冻结全部 `define` ➔ **Phase 2（Compile & Apply）**统一编译执行全部 `run`，规避跨文件加载时序竞态。
- **统一引用规则与带量纲变量**：
  - 全局资源/注册项统一使用 `<namespace>:<path>`；文档内部引用统一使用 `$locals.*` / `$vars.*`；
  - 变量值显式携带量纲单位（如 `"30 block"`、`"1000 ms"`、`"33.2 deg/s"`），在 Phase 1 执行静态维度校验（同维度支持无损换算，跨维度直接报错拒绝）。
- **单位系统与速率基准定死**：
  - 明确物品局部画布单位（`px@16` / `px@32` / `px@64` / `unit`）、世界长度单位（`block`）、角度单位（`deg` / `rad`）、时长单位（`ms` / `tick`）以及固定速率基准（`rateBase: "s"`）；
  - 圆环刻度统一命名为 `notches`（或 `divisions`），避免与时间单位 `tick` 发生词汇冲突；颜色字段支持 `"#RRGGBB"` / `"#AARRGGBB"` 字符串并兼容整数输入。
- **统一 `run[]` 项结构、`on × op` 显式合法矩阵与 `defaults` 分组**：
  - 所有 `run` 项严格同构：`on / op / target? / meta? / params`，路由头与 `params` 分层缩进；
  - `defaults` 拆分为 `defaults.common`（`namespace / group / units`）与 `defaults.runtime`（`tier / lifeMode / priority / renderPriority / includeOnce / restart / cost`，仅作用于运行期触发类操作）；
  - 固化 `on × op` 合法矩阵，由 `op` 唯一承担动作动词（如 `surface2d.hud` 的 `open / patch / close / push`，不再在载荷内重复 `action`）。

#### 3. 3D 声明式编译器迁入 `epiphy-fx3d` 与脚本退役规划
- **底层共享几何原语（`dev.epiphy.fx3d.item.geom`）**：
  - `ItemLocalFrame`：统一像素画布与局部空间标架换算；
  - `ParametricRibbonBaker`：统一圆环、残弧、波浪环、刻度（`notches`）与多股螺旋的路径扫掠，`stroke` 采用对称结构（主带体 + 可选 `cross` 副带子块 + 可选 `core` 芯线子块）；
  - `PointInstanceBaker`：通用锚点几何实例化器（支持 `quad` / `cross2` / `cross3` / `octa` 形态，三正交星芒作为其预设参数）；
  - `SurfaceOverlayBaker`：双面贴合覆层烘焙器。
- **v6 过渡映射与淘汰**：
  - 底层仅维护一套 V7 内核编译器；旧版 v6 声明与链式 `fx()` 通过独立前置映射层（`Item3DV6Adapter`）无损转换为 V7 内核输入，保留若干版本过渡期后整体删除该适配层。
- **低成本退役测试端脚本渲染器的建议顺序**：
  1. 先迁入轻量世界 3D 实例池与通道接收 ➔ 退役 `Epiphy的-空间特效渲染器.js`（74 KB）；
  2. 迁入 3D 物品声明式编译器并暴露同名顶层门面 ➔ 退役 `Epiphy的-物品三维渲染器.js`（109 KB），使现有测试脚本尽量零改动；
  3. M4 迁入 `PROTO` 2D 调度状态机后 ➔ 退役 `Epiphy的-平面渲染器.js`（476 KB）。

#### 4. 现存代码待优先收口项
- **统一 `EpiphyModuleRegistry` 与 `EpiphyBridgeRegistry` 真值源**：当前 `surface2d.fbo` / `surface2d.accel` 等标识在两张互不相通的注册表中重复维护，且已出现 `gui_hooks` 与 `guiHooks` 等命名漂移；需合并为唯一强类型 `EpiphyCapability` 枚举并联动静态声明与运行期后端状态。
- **光影管线软探测与世界平面 FBO 保护**：按 §5.4 落地基于公开 `IrisApi.isShaderPackInUse()` 的可选 `compat` SPI 与 `FboCachePool` 绑定恢复保护。

---

## 6. 网络协议、双轨持久化继承与 KubeJS 协同分工

### 6.1 网络层：紧凑二进制帧传输 + JSON Schema 契约对齐
- **通道划分**：基于 Forge `NetworkRegistry.newSimpleChannel` 建立 `epiphy:main` 多路复用协议通道（协议主版本管理，客户端连接时自动握手校验）；
- **紧凑二进制序列化**：保留已归档协议 [`docs/archive/proto_v6_schema.json`](proto_v6_schema.json) 的核心逻辑字段语义并在原生层升级对齐 V7 强类型契约，在网络线上采用 `FriendlyByteBuf` 按位掩码（BitMask）仅编码非默认字段，降低高频 `action: 'patch'` 增量包载荷体积。

### 6.2 存储层：严守「随档回滚 vs 外置抗回滚」数据边界与单向升级迁移
完全继承 [`README-LLM.md`](../../README-LLM.md) §4 确立的双轨数据边界，并提供**旧存档首次启动单向自动迁移**（**注：不保证从原生 Mod 降级回旧 KubeJS 纯脚本版时数据完整可读，升级前玩家应自行备份存档与 `epiphy-data/`**）：

| 数据类别 | KubeJS 阶段位置 | 原生 Mod 阶段位置 | 自动迁移策略（仅单向升级） |
| :--- | :--- | :--- | :--- |
| **随存档同步回滚的世界状态**<br>（方块追踪表、`world_plane` 全息牌、退出 HP 恢复、事件倒计时） | `saves/<world>/kubejs_epiphy_tracked_blocks.json`<br>`saves/<world>/kubejs_epiphy_world_planes.json`<br>`persistentData` | 原版维度/世界级 `SavedData` (`data/epiphy_*.dat`) 或 `saves/<world>/epiphy/*.json` | 世界加载时若新存储为空且检测到旧 `kubejs_epiphy_*.json`，自动解析导入新存储并将旧文件重命名为 `.migrated_to_mod.bak`（降级回旧 KubeJS 版不保证可读） |
| **抗回滚安全、审计与跨档索引**<br>（权限阀授权、`revocations.json` 墓碑、`auth_mode.json`、`worlds_index.json`、外部运行日志） | `<gameDir>/epiphy-data/` | **保持原路径 `<gameDir>/epiphy-data/`**（**硬性安全红线：权限设置等安全配置文件严禁存放在 `saves/<world>/` 存档目录内部，亦绝不从存档内部导入任何旧权限文件**，由 `EpiphyDataManager.requireExternalSecurityPath` 双端强制拦截，防止存档回滚复活已撤销权限或外来地图夹带提权配置） | 原外部权限授权、撤销墓碑与世界分叉记录在升级为原生 Mod 后直接接管；后续随 Mod 迭代扩充的新字段不保证旧 KubeJS 脚本逆向兼容 |

### 6.3 `EpiphyKubeJSPlugin`：通过 KubeJS 调用原生 Mod 接口的推荐模式与兼容预期
当整合包同时安装了 `KubeJS` 时，`epiphy-compat` 中的 `EpiphyKubeJSPlugin` 自动激活：
- 通过 `registerBindings` 直接暴露底层由原生 Kotlin/Java 驱动的 `EpiphySpec`、`EpiphyServerCore`、`EpiphyBlockTracker`、`EpiphyWorldOps`、`EpiphyPermissionValve`、`Epiphy2DSurface` (`ScreenDanmaku`)、`Epiphy2DRenderer` (`ScreenDanmakuClient`)、`Epiphy3DFXServer`、`Epiphy3DFX`、`EpiphyItem3DRenderer` 与 `EpiphyAudio`（所有字段与方法均遵循「1 主标准名 + 至多 2 个显式官方别名」契约）；
- **广泛支持的推荐脚本模式**：如果需要以脚本形式使用 Epiphy 组件，**通过 KubeJS 调用 Mod 形式直接暴露的上述接口是官方推荐的标准做法，并将获得长期广泛支持**（原生 Mod 承担重型计算、安全底座与 GPU 渲染管线；KubeJS 专注于合成表修改 `合成表-*/`、Tag 归集与热重载联动调用）；
- **存量旧脚本兼容预期**：原有的 KubeJS 脚本在 Mod 化后仍能通过相同调用方式获得**行为类似**的功能，但鉴于接口在大版本升级后会持续演进，未适配旧脚本可能出现 Bug 属预期行为，且大更新中不兼容的旧特性不会特意逆向修补；
- **下游 JS 脚本免许可证声明**：因 `.js` 脚本天然需将源码直接随包分发到玩家电脑上，下游基于 KubeJS 和 Epiphy 组件编写的 `.js` 脚本无需声明许可证。

---

## 7. 分里程碑渐进实施路线图（Milestones M0 ~ M5）

遵循 §1.4 确立的 **「`legacy-kubejs` 封存 & `main` 根目录铺开 ➔ 夯实 `Core` 鲁棒底座并攻克 KubeJS 阻塞原语（不急于吞并脚本）➔ 改动脚本将低效高危部分绑定至原生 `Core` ➔ 引擎全量深化与收口」** 路线推进：

### 7.1 进度总览（按当前仓库源码核对）

下图中的状态只依据当前 `main` 分支源码是否存在对应实现来标注；「部分完成」节点在下表「当前状态」列写明已落地与未落地的具体项。

```mermaid
flowchart LR
    M0["M0 分支封存与工程脚手架"]:::done --> M1["M1 Core 底座与阻塞原语"]:::done
    M1 --> M2["M2 批算子与脚本绑定"]:::done
    M2 --> M3["M3 区块引擎原生化"]:::done
    M3 --> M4["M4 双端调度与二进制协议"]:::partial
    M4 --> M5["M5 治理收编与封版"]:::partial

    M1 --> X1["插入阶段 · 控制总线与 EOM<br/>(epiphy-bus / epiphy-object-model)"]:::done
    X1 -. "权限阀原生化提前完成" .-> M5
    X1 -. "fx3d.item 执行器接替脚本" .-> M2

    classDef done fill:#d9f2d9,stroke:#3c8d3c,color:#1b3d1b
    classDef partial fill:#fff1cc,stroke:#c99a1a,color:#4d3a00
    classDef todo fill:#eeeeee,stroke:#888888,color:#333333
```

> 图例：绿色 = 已完成；黄色 = 部分完成；灰色 = 未开始。「插入阶段」是原计划之外、在 M1 之后插入的控制总线与对象模型工作，详见 [`control-bus-architecture-proposal.md`](../control-bus-architecture-proposal.md) §5.2。

### 7.2 里程碑交付物与验收门禁

| 里程碑 | 核心交付物 | 关键验收门禁（Definition of Done） | 当前状态 |
| :--- | :--- | :--- | :--- |
| **M0：分支封存与根目录模组脚手架** | 纯脚本归档至 **`legacy-kubejs`**（`v6.3.0-kubejs-eol`）；在 `main` 根目录铺开 `kotlinforforge 4.12.0` + `MixinBooster` + `mixinextras-forge` 工程、双别名 Schema JUnit 与字节码隔离门禁 | `./gradlew check build` 全绿；无 `kotlin/` `kotlinx/` 字节码打入模组包；`EpiphyMod.class` 无直接客户端类引用 | 已完成 |
| **M1：Core 鲁棒底座与 KubeJS 阻塞原语攻坚** | 不急于合并业务脚本，打磨 **`AtomicJsonStore`、`EpiphyDataManager`、`EpiphyLogEngine`、`EpiphyDebugHub`**，并实现原 KubeJS 阶段受限的 **`FboCachePool`、`AbstractContainerScreen`/`GuiGraphics` 夹心与贴图重映射 Mixin、`ui_masked_fill` 着色器、去 CCL 物品渲染钩子与 `SoundEngine` `@Accessor`** | 存储损坏隔离锁、`.bak` 自愈、复制存档分叉、异步日志限频折叠 JUnit 全部通过；客户端 Mixin 生成完整 SRG `epiphy.refmap.json` 且 `reobfJar` 构建通过 | 已完成（功能模块 Mixin 已接入 `EomMixinPluginBase` 与 `@V7Envelope` + `@EomNode`） |
| **M2：热路径批算子补齐与脚本侧绑定改造** | 补齐 2D 图集分桶逐字批引擎与 3D 顶点批发射算子，并退役原 2D/3D/音频过渡通用组件脚本 | 卸载 `CodeChickenLib` 后声明式 3D 物品仍正常绘制多层几何与着色器；同一深度阶段跨 $K$ 张字体图集页的逐字渲染 `getBuffer` 调用次数收敛至 $K$，且单件物品渲染不打断容器界面其他槽位的共享缓冲批次 | 已完成（原生批算子与 `surface2d` / `fx3d` / `audio` 模块均已落地，原 2D/3D/音频通用组件 `.js` 脚本已全部退役移除） |
| **M3：方块追踪与地形批处理引擎原生化** | 完成 `LevelChunk.setBlockState` 观察 Mixin、`LevelChunkSection` Palette 预筛扫描算子、`NativeBlockTrackerService` 全服唯一共享池与 `SavedData` 持久化，以及精简独立 `WorldOps` 方案 B | 未含目标方块的区块段在调色板预筛阶段直接跳过 4096 格状态遍历；全服方块变更由 `LevelChunkBlockChangeMixin` + `BlockChangeHook` 统一捕获，功能模块禁止自建重复扫描队列 | 已完成（`NativeBlockTrackerService` + `LevelChunkBlockChangeMixin` + `NativeBlockTrackerSavedData` 收口至 `epiphy-core`；`Surface2DBlockTracker` 已瘦身为薄订阅者；`WorldOps` 按方案 B 精简独立留存于脚本层） |
| **M4：视听双端原生调度与紧凑二进制协议** | 落地原生 2D/3D/音频双端状态机、`epiphy:main` `FriendlyByteBuf` 紧凑二进制帧、`world_plane` 3D 射线交互、独立 `:epiphy-audio` 子模块及三级条件 UI 接管管线 | 协议编解码往返单测全过；按 §7.3 五元组协议导出压测场景实测遥测报告；界面切换或关闭时自动回收会话级重映射与过期离屏 FBO | 部分完成：`:epiphy-surface2d`、`:epiphy-fx3d`、`:epiphy-audio` 双端状态机与紧凑二进制帧已落地，旧音频双端 JS 脚本已退役；三级条件 UI 接管管线（L2/L3 Boss 血条/第三方 GUI 替换）与 §7.3 五元组实机压测遥测报告尚未完成 |
| **M5：低频治理模块收编、单向迁移与封版** | 收编权限阀至 `epiphy-bus` 并提供旧档 `kubejs_epiphy_*.json` 单向导入器（`Epiphy的-基础bug修复.js`、`创造模式栏-epiphy.js` 与纯数据合成表按职责继续保留在 KubeJS 层） | 客户端与 Dedicated Server 双环境集成验证通过，正式发布原生 Mod（纯 KubeJS 旧版进入 EOL） | 部分完成：权限阀已原生化至 `epiphy-bus`；基础 bug 修复（由门禁锁定留存 KubeJS）与创造模式栏继续为 KubeJS 脚本，旧档导入器未实现 |

### 7.3 性能验收度量方法与五元组协议
为杜绝脱离测量口径与环境前提的主观数字声明，所有渲染与服务端热路径的性能评估统一遵守以下规范：

1. **自动化 CI 结构复杂度门禁（硬件无关）**：
   - 在 `./gradlew check` 单元测试中直接验证调用次数与批次结构不变量（如跨图集分桶后的 `MultiBufferSource.getBuffer` 次数、跨语言边界调用次数、是否误触发外层共享 `BufferSource.endBatch`、稳态循环内是否产生多余集合分配）。
2. **实机遥测环境五元组（记录任何实测耗时数字时必填）**：
   - **计时边界**：严格区分渲染线程 **CPU 提交段壁钟耗时**（`System.nanoTime()` 包裹顶点变换与 `VertexConsumer` 写入；若包含显式 `endBatch` 则单独统计驱动提交耗时）与 **GPU 阶段耗时**（OpenGL `GL_TIME_ELAPSED` 异步查询，衡量片元着色器与混合带宽开销）；
   - **分辨率与缩放**：窗口实际像素分辨率与 `GUI Scale`（例如 `1920x1080 @ Scale 2` 与 `3840x2160 @ Scale 4` 下片元着色器负载相差 4 倍）；
   - **管线环境**：纯原版无光影 / 安装 `ModernUI`（SDF 开启状态）/ 安装 `Iris` 及具体光影包开启状态（开启光影时 `MultiBufferSource` 被替换为扩展顶点格式缓冲，CPU 写入与批次刷写路径与原版完全不同）；
   - **负载规模**：并发实例数、可见字符数或顶点数、描边精度档位；
   - **统计分布**：连续采样不少于 300 帧后的 `Avg / P95 / P99 / Max` 微秒读数。

---

## 8. 关键技术风险与前置防控矩阵

| 潜在风险点 | 风险等级 | 前置工程防控措施 |
| :--- | :---: | :--- |
| **1. 误将 `kotlin-stdlib` / `kotlinx-*` 打入模组 Jar 引发 KFF `LinkageError`** | 高 | 严格依赖 `thedarkcolour:kotlinforforge:4.12.0` 模块层提供 Kotlin 运行时，构建脚本增加 Jar 产物检查任务，一旦发现产物 Jar 内含 `kotlin/` 或 `kotlinx/` 字节码立即构建失败。 |
| **2. 专用服务端（Dedicated Server）误加载客户端类 (`ClassNotFoundException` / `NoClassDefFoundError`)** | 高 | 严禁在双端共享数据类或 `runForDist` 内联块的方法引用签名中直接出现 `Minecraft`、`PoseStack`、`ShaderInstance`、`VertexBuffer` 或 `@OnlyIn(Dist.CLIENT)` 事件类；`runForDist` 统一通过无客户端类型参数的 `EpiphyClientBootstrap.init(MOD_BUS, FORGE_BUS)` 跳板分流；M0 即配置 Gradle `runServer` 自动化冒烟门禁。 |
| **3. FBO 离屏缓存半透明文本/图元二次混合发黑（Alpha 衰减失真）** | 中高 | 向 `TextureTarget` 离屏绘制时写入预乘 Alpha（Premultiplied Alpha），将 FBO 贴回主屏幕或 3D 世界平面时固定使用 `RenderSystem.blendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)`，绘制完毕在 `finally` 中恢复标准混合方程。 |
| **4. Iris / Oculus 及分支光影管线与自定义 Core Shader / FBO 冲突** | 中高 | 遵守 §5.4 分层兼容策略：2D HUD 与 `seeThrough` 标注独立于光影 `Final` 后渲染；依赖世界深度的 3D 内容与世界平面通过公开 `IrisApi.isShaderPackInUse()` 软探测自动切换至标准 `NEW_ENTITY` 管线、按声明式材质 `shaderPackFallback` 降级/屏蔽，并在世界阶段禁用或保护 FBO 绑定恢复。 |
| **5. 可选联动 Mod（KubeJS / ModernUI / Curios）未安装时引发类验证错误** | 中 | 所有可选联动代码物理隔离在独立包 `dev.epiphy.compat.<modid>.*`，主模块仅在确认 `ModList.get().isLoaded("<modid>")` 为 `true` 后通过独立桥接入口触发类加载，并在 CI 分别运行“全装联动”与“仅 Forge + KFF 纯净”两套启动测试。 |
| **6. Kotlin 隐式装箱或非 `inline` 扩展污染每帧渲染热路径与 `PoseStack` 安全性** | 低中 | 底层顶点发射、矩阵栈变换、字素查表与 Mixin 类强制使用纯 Java 17 或 Kotlin 基本类型数组（`FloatArray` / `IntArray`）+ 自建带 `try / finally` 的 `inline fun PoseStack.withPose`（禁用 `kfflib` 非内联且无 `finally` 的 `PoseStack.use`），通过 JFR 监控确保稳定态渲染热路径每帧堆分配趋近于 `0 Bytes`。 |

---

## 9. 长期演进蓝图：共享底座与同级可插拔模块化架构

在核心能力收敛稳定后，Epiphy 将按**「零游戏依赖契约层 (`epiphy-api`) + 共享运行底座 (`epiphy-core`) + 同级独立功能模块 + 可选聚合发行包」**的分层架构演进，支持按需分散安装与单 JAR 聚合分发两种形态：

### 9.1 分层职责与 `epiphy-api` 扩张边界
1. **五层受控总线与同级功能模块解耦（详见 [`docs/control-bus-architecture-proposal.md`](../control-bus-architecture-proposal.md)）**：
   - `epiphy-core` 收敛为纯基础设施底座（外置存储、配置框架、异步日志、诊断遥测、全服唯一 `NativeBlockTrackerService`、栈水位线与异常熔断、单次认领内核桥）；
   - `epiphy-object-model` 为纯 Java 17 零前置（零子工程依赖、零 Kotlin 依赖）独立库，自包含 **`Epiphyllum oxypetalum` [昙]（`Epiphy Object Model` / `EOM`）** 声明契约、五级准入仲裁、Kahn DAG 拓扑编译与冷路径多继承展平内核；
   - `epiphy-bus` 作为独立编译的控制总线子模块（原生化权限阀 + 控制治理 + `EOM` 编排），在打包期与 `epiphy-core` + `epiphy-object-model` 嵌合产出标准底座 `core-bus`（另提供不含控制总线的极简 `core-lite` JAR，两者共用 `modId = "epiphy"` 互斥）；
   - 2D 平面渲染（`epiphy-surface2d`）、3D 物品与空间特效（`epiphy-fx3d`）、空间音频（`epiphy-audio`）作为单向面向 `epiphy-api` / `epiphy-object-model` / `epiphy-core` 契约与受控窗口的独立功能模块，彼此间及对 `epiphy-bus` 保持零横向依赖。
2. **`epiphy-api` 的零游戏依赖薄契约策略**：
   - `epiphy-api` 始终保持**零 Minecraft / Forge 类库依赖且不含重型编译器实现**（纯 JVM 薄契约层），承接跨模块共享的协议模型（V7 声明式基座与 `object_model@1`）、`ControlBusSpi`、`BusTextCatalog`、`DirectCoreWindow`、六态可用性决策矩阵、通用缓存与几何算法，以及可选软联动桥接口 **`EomGovernanceBridge`**。

### 9.2 目标模块拓扑与双形态分发机制
```mermaid
flowchart BT
    API["epiphy-api<br/>(纯 JVM 薄契约 / V7 / ControlBusSpi / BusTextCatalog / EomGovernanceBridge)"]
    EOM["epiphy-object-model<br/>(纯 Java 17 零前置 EOM 独立库)"]
    CORE_BUS["core-bus (epiphy-core + epiphy-object-model + epiphy-bus 嵌合, modId: epiphy)<br/>(外置存储 / 方块追踪 / 日志 / 诊断 + 三态权限阀 / V7 治理 / EOM 编排)"]
    CORE_LITE["core-lite (epiphy-core + epiphy-object-model + 直通桩, modId: epiphy)<br/>(无权限治理极简底座，与 core-bus 互斥二选一)"]

    S2D["epiphy-surface2d<br/>(2D 平面合成 / 文字合批 / FBO / GUI 拦截)"]
    FX3D["epiphy-fx3d<br/>(物品 3D 图层 / 空间三维图元 / Shader)"]
    AUDIO["epiphy-audio<br/>(双端空间声场 / 3D OpenAL Accessor / 音乐避让)"]

    BUNDLE["epiphy-bundle (可选聚合发行包)<br/>通过 Forge 原生 Jar-in-Jar 打包 core-bus + surface2d + fx3d + audio + mixinextras"]

    CORE_BUS --> API & EOM
    CORE_LITE --> API & EOM
    S2D --> API
    FX3D --> API
    AUDIO --> API
    S2D -. "编译期注解处理<br/>(@V7Envelope / @EomNode)" .-> EOM
    FX3D -. "编译期注解处理" .-> EOM
    AUDIO -. "编译期注解处理" .-> EOM

    BUNDLE -. jarJar 聚合 .-> CORE_BUS
    BUNDLE -. jarJar 聚合 .-> S2D
    BUNDLE -. jarJar 聚合 .-> FX3D
    BUNDLE -. jarJar 聚合 .-> AUDIO
```

- **分散独立分发**：底座（`core-bus` 或极简 `core-lite`）、独立纯 Java 前置库 `epiphy-<ver>-object-model.jar` 与各同级功能模块（`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio`）各自产出标准 JAR，拥有独立 `modId`、独立 `mods.toml`、独立 `*.mixins.json` / `*.refmap.json`。
- **单 JAR 聚合分发（`epiphy-bundle`）**：采用 Forge 1.20.1 原生支持的 **`Jar-in-Jar`（`META-INF/jarjar/metadata.json`）** 将 `core-bus`、各独立功能模块 JAR 及 `mixinextras-forge` 打包为单个聚合发行包，避免类合并式 Fat-Jar 导致的 `mods.toml` / `refmap` / `lang` / SPI 覆盖问题；同时借助 Forge 原生 `SemVer` 版本仲裁去重机制，允许用户在保留聚合包的前提下单独放入更高版本的独立子模块进行覆盖升级。

### 9.3 模块隔离与演进约束
1. **Mixin 与职责正交归属**：
   - `LevelChunkBlockChangeMixin` 与 `PoseStackAccessor` 归属 `core`；容器槽位与 `GuiGraphics` Mixin 归属 `surface2d`；`ItemRendererMixin` 归属 `fx3d`；4 个音频 `@Accessor` 归属 `audio`；外部对 `dev.epiphy.(core|bus|api).*` 的 Mixin 注入由 `epiphy-bus` 在准备完成后执行非空反向审计并披露于 `/epiphy debug`。
2. **字节码与依赖方向门禁**：
   - 在字节码与构建测试门禁中强制约束 `epiphy-object-model` 对仓库内其他子工程零依赖、`epiphy-core` 不反向引用 `bus` / `surface2d` / `fx3d` / `audio`，且 `surface2d` / `fx3d` / `audio` 之间禁止横向交叉引用。
