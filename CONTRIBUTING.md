# 贡献与发布生命周期指南 (`CONTRIBUTING.md`)

> **许可证声明 (License)**：  
> ```text
> Licensed under RAL v1.6.
> Additional Terms: RAL-ECO-MC v1.0 (see LICENSE-ECO-MC.md)
> ```
> 单行标识：`RAL-1.6 WITH RAL-ECO-MC-1.0`（主许可证见 [`LICENSE.md`](LICENSE.md)，Minecraft 生态附加条款见 [`LICENSE-ECO-MC.md`](LICENSE-ECO-MC.md)）。  
> **快速关联**：[项目总览 (`README.md`)](README.md) · [English README](README_EN.md) · [下一阶段演进总纲](docs/next-stage-evolution-roadmap.md) · [AI 协作宪章 (`AGENTS.md`)](AGENTS.md) · [工程宪章](.agent/rules/epiphy-engineering-charter.md)

欢迎参与 **Epiphy** 的开发、测试、翻译与反馈。本指南用尽量短的篇幅说明项目的演进节奏、发版渠道、协作边界与本地门禁避坑点，帮助你以最低摩擦参与进来。

---

## 1. 开发生命周期与协作模型

首次参与或接手已有工作，请先读[生命周期模型与交接检查](docs/engineering-lifecycle-proposal.md#engineering-handoff)。判断新功能归属时参阅[设计哲学](docs/design-philosophy.md)。提交前从仓库复核其他人能否继续，尤其注意只在讨论中说明的限制和否决理由。

1. **提出需求与确定归属**
   - [提出建议](.github/ISSUE_TEMPLATE/feature_proposal.yml)时说明你在做什么、哪里受阻、怎样算解决。无需设计 API。维护者负责判断产品归属，超出 Epiphy 定位的功能按独立产品处理。
   - 新能力先从任务倒推最小支撑，再评估其他使用者和长期成本。探索脚本可以丢弃，保留可复验的结论。按风险分轮交付低耦合增量，通过调试、审计和压力测试决定下一轮。详见[产品边界与开发过程](docs/engineering-lifecycle-proposal.md#产品边界与开发过程)。
2. **主干与分支策略**：
   - **`main`**：唯一活跃开发主干（Trunk-Based），所有常规开发、Bug 修复与功能演进均合入 `main`，发版通过 Git Tag 标记；不维护长期 `develop` 分支。
   - **跨 Minecraft 大版本分支（未来按需）**：后续适配如 1.21+ 等跨代 MC 版本时，再按版本切出独立维护分支（如 `mc-1.20.1`）。
   - **`legacy-kubejs`（已归档 EOL）**：纯 KubeJS 脚本格式实现组件本体的历史封版分支（Tag `v6.3.0-kubejs-eol`），不再维护。
3. **决策机制（BDFL + 开放协作）**：
   - 欢迎社区通过 Issue、反馈和 PR 共同完善项目；同时项目仍处于活跃演进期，核心架构、协议边界与视觉方向由项目作者最终拍板。

---

## 2. 发版渠道与稳定度分级

> **当前阶段说明（尚未对外发版）**：项目目前尚未对外发布过任何公开版本（GitHub Releases 暂无发行包，也尚未启用自动产出构建包的 CI 工作流），现阶段所有测试与使用均通过拉取仓库源码自行构建获取。`gradle.properties` 中的 `0.1.0-alpha.1` 是内部开发测试惯用标识，历史标签 `v6.3.0-kubejs-eol` 仅用于归档旧纯脚本实现；下表五级渠道描述项目面向后续公开发行的制度设计。

### 2.1 五级发版渠道（面向后续发行的制度分级，按成熟度由高到低）

| 渠道名称 | 版本号 / Tag 形态 | 目标受众 | 准出门禁与质量基线 | 兼容性与数据承诺 |
| :--- | :--- | :--- | :--- | :--- |
| **稳定版 (`Release` / `Stable`)** | `X.Y.Z`<br>Tag `vX.Y.Z`<br>*(GitHub Release)* | 普通玩家、公开整合包、生产服务器 | 全仓 `./gradlew check build` 通过；核心路径实机核验通过；破坏性变更已记入 [`docs/migration-ledger.md`](docs/migration-ledger.md) | 对**稳定面 (`Stable`)** 公开契约与外置数据保持向后兼容；破坏性变更仅在主版本变更时出现并附迁移说明 |
| **发布候选版 (`RC` / `Pre-release`)** | `X.Y.Z-rc.N`<br>Tag `vX.Y.Z-rc.N`<br>*(GitHub Pre-release)* | 准备升级的整合包作者、最终核验者 | 全仓 `./gradlew check build` 通过；特性已冻结，仅修复阻断或严重缺陷，接近正式发布状态 | **稳定面**保持与目标正式版一致；仅做最终回归与细节修正，建议升级前备份 `epiphy-data/` |
| **公测版 (`Beta`)** | `X.Y.Z-beta.N`<br>Tag `vX.Y.Z-beta.N`<br>*(GitHub Pre-release)* | 尝鲜整合包作者、协助测试的玩家与贡献者 | 全仓 `./gradlew check build` 通过；大阶段核心功能已成型，用于广泛收集体验与多 Mod 兼容反馈 | **稳定面**尽量保持兼容；**实验面 (`Experimental`)** 允许按反馈微调或改写，使用前请备份 `epiphy-data/` |
| **早期内测版 (`Alpha`)** | `X.Y.Z-alpha.N`<br>Tag `vX.Y.Z-alpha.N`<br>*(GitHub Pre-release)* | 开发者、早期内测者 | 在节点上经筛选与基础冒烟验证，**比 `Nightly Build` 稍安全**，但功能尚未收齐、局部结构仍可能重做 | **无向后兼容与数据格式稳定承诺**；可能存在已知半成品与改动，使用前请备份存档与 `epiphy-data/` |
| **每日构建 (`Nightly Build`)** | `X.Y.Z-nightly.<YYYYMMDD>.<shortsha>`<br>*(规划中的 CI 滚动快照，当前未启用)* | 核心开发者、高阶测试者 | 规划在启用发布流水线后随 `main` 主干产出快照（现阶段请直接拉取 `main` 本地自行构建），仅要求当次提交编译与基础门禁通过 | **无稳定性、兼容性与存档可读承诺**；仅用于追踪最新提交与排查问题，使用前务必完整备份存档与 `epiphy-data/` |

### 2.2 能力稳定度分级

为了让下游使用者明确哪些接口可以放心长期依赖、哪些模块仍在快速打磨，仓库能力分为三档：

- **稳定面 (`Stable`)**：`V7` 基础声明式协议、`epiphy-api` 公开契约、`epiphy-core` 外置存储布局、`EpiphyControlBus` 网关，以及 `EpiphyNative` 上的**受控提交与查询入口**（`submitV7Program` / `upsertV7Program` / `validateV7Program` / `checkCapability`）——通过 KubeJS 调用原生 Mod 的上述受控接口为**长期受支持、欢迎贡献与反馈**的用法（除非未来 KubeJS 本身不再作为新版 MC 的主流脚本工具）。*注：遗留直通取引擎实例接口 `EpiphyNative.get*` / `require*` 在 `core-bus` 与聚合包下默认关闭（仅 `-Depiphy.devMode=true` 调试模式开放），不属于默认稳定面。*
- **实验面 (`Experimental`)**：尚在迭代验证中的新特性（例如规划中的全域 2D GUI 安全接管、EOM 行为类编译器新前端等），文档与配置项中会显式标注；在升格为稳定面前，允许在 `Nightly Build`、`Alpha` 与 `Beta` 阶段自由调整。
- **已终止 (`EOL`)**：以纯 KubeJS 脚本格式实现并提供组件本体的历史版本（`legacy-kubejs` 分支），已停止官方维护。

---

## 3. 参与方式：小改直提，大改先议

因为项目思路仍在持续演进，遵循 **「小改直接提 PR，大改先开提案对齐」** 能最大程度避免重复劳动或方向偏差：

### 可直接提交 PR 的改动
- 修复明确的 Bug 或边界崩溃（附带最小回归测试更佳）；
- 补齐、修正或润色中英双语本地化（`assets/<modid>/lang/{en_us,zh_cn}.json`）；
- 改进**通过 KubeJS 调用原生 Mod** 的桥接体验（`epiphy-core/src/compat`、`epiphy-bus/src/compat`）与报错提示；
- 补充单元测试、文档勘误或 V7 声明式示例；
- 经 Issue 确认后的明确收尾任务（见 [`docs/next-stage-evolution-roadmap.md`](docs/next-stage-evolution-roadmap.md)）。

### 须先开 Issue / 提案对齐再动手的改动
- 修改 `:epiphy-api` 公开契约或新增 V7 顶层能力；
- 调整控制总线安全边界、权限阀策略或 `:epiphy-object-model`（EOM）核心仲裁/织入机制；
- 新增独立子模块、第三方依赖，或大范围改动控制台/UI 架构。

> **关于新能力提案**：请按 **「遇到什么问题 ➔ 抽象出什么通用底层机制 ➔ 可以服务哪些具体场景」** 描述，不接受把特定整合包道具、特例玩法硬编码进核心模块的提案。

---

## 4. 五分钟上手：模块速查与门禁避坑

### 4.1 我想改什么 ➔ 去哪个目录

| 你想做的事 | 对应目录 |
| :--- | :--- |
| V7 协议契约、量纲、面板 SPI 接口 | `epiphy-api/`（纯 JVM，零 MC/Forge 依赖） |
| EOM 受管对象模型、仲裁、DAG 与 Mixin 织入器 | `epiphy-object-model/`（纯 Java 17，零 Kotlin 与游戏依赖） |
| 外置存储、资产下放、数据包 V7 加载、方块追踪、日志 | `epiphy-core/src/main/` |
| 通过 KubeJS 调用原生 Mod 的桥接网关 | `epiphy-core/src/compat/` · `epiphy-bus/src/compat/` |
| 控制总线、权限阀（布尔放行/拒绝裁决 + 撤销墓碑 + 按名授权确认令牌）、`/epiphy` 指令、外部 Mixin 审计 | `epiphy-bus/src/main/` |
| 2D 平面合成、富文本、FBO、控制台界面与 Studio | `epiphy-surface2d/` |
| 3D 物品图层与世界空间特效 | `epiphy-fx3d/` |
| 3D 空间音频、多格式流式解码与 OpenAL 控制 | `epiphy-audio/` |
| 纯服务端分帧空间批处理、结构放置与撤销回滚 | `epiphy-worldops/`（纯服务端，零 Mixin、零反射） |

### 4.2 一页概念地图与核心术语速查

初次阅读仓库时，各核心概念按三层职责划分（括号内为深读入口）：

| 层次 | 术语 | 一句话含义 |
| :--- | :--- | :--- |
| **治理层** | `BusOperatingMode` | 控制总线运行模式（`GOVERNED_CORE_BUS` 受控模式 / `CORE_LITE_UNMANAGED` 轻底座 / `FAULT_QUARANTINED` 故障只读隔离）。详见 [控制总线规范](docs/control-bus-architecture-proposal.md)。 |
| **治理层** | 权限阀与撤销墓碑 | `NativePermissionValve` 执行布尔放行/拒绝裁决（`AccessDecision.allowed`）与 `namegrant` 两步确认令牌；`PermissionValveStore` 在 `epiphy-data/` 外置落盘授权与抗存档回滚的 `revocations.json` 墓碑。 |
| **EOM 托管层** | 阶段 A 准入 / 阶段 B 拓扑 | 阶段 A 按五档主权等级（`HOST_BASELINE > OPT_IN > TARGETED > PEER > GLOBAL`）与作用域（`COMPOSABLE` / `ISOLATED`）仲裁谁能生效；阶段 B 按 `before`/`after` 做 Kahn DAG 排序，归约分组由 `CompiledDispatchPlan` 预编译执行。详见 [EOM 手册](docs/eom-guide-and-examples.md)。 |
| **EOM 托管层** | 治理撤销 vs 运行熔断（双锁存器） | `EomFastGate` 为每个受管节点维护独立整数槽：治理撤销禁用 `unitId`/`owner` 并关闭槽位；运行熔断在异常达阈值时跳闸旁路，复位熔断不会清除治理撤销记录（均为槽位开关，非运行期字节码重转换）。 |
| **EOM 托管层** | 冷路径对象模型 | `CompiledObjectGraph` 在加载/重载冷路径求值类间多继承字段与关系补丁，热路径零查表。 |
| **V7 与扩展层** | V7 清单 / `Studio` / `EpiphyControlBus` | `V7` 是跨数据包、KubeJS 与原生的统一声明式协议；`EpiphyStudioScreen` 是可视化编辑与双向导入导出工作台；`EpiphyControlBus` 与 `EpiphyNative.submitV7Program` 为受控调用入口。 |

### 4.3 本地构建与验证命令

- 环境要求：**JDK 17**（仓库 Wrapper 声明 **Gradle `8.12.1`**，根构建脚本已固定 `Kotlin 2.2.21`、`ForgeGradle 6.0.54`、`MixinGradle 0.7.38`；`Librarian 1.+` 在当前验证缓存中解析为 `1.2.0.7-dev-SNAPSHOT`，无缓存干净环境的首次联网拉取留待独立机器复核）。
- 提交 PR 前请至少在根目录运行：

```bash
./gradlew check build
```
*(Windows PowerShell 使用 `.\gradlew.bat check build`)*

### 4.4 避坑：`./gradlew check` 自动守护的 5 条硬红线

本仓库将核心工程红线写进了自动化测试（`EngineeringCharterGuardTest`、`BytecodeSafetyGuardTest`、`verifyModularArchitectureAndBundle`），提前看这 5 条可省去大部分来回修改：

1. **编码与许可证头**：全部文本文件使用 **无 BOM 的 UTF-8**；新增 `.kt` / `.java` 源码文件首行保留标准 RAL-1.6 许可证注释头。
2. **双语本地化与单职责归属**：玩家可见文案严禁源码硬编码单语，必须同步维护对应模块自己的 `assets/<modid>/lang/zh_cn.json` 与 `en_us.json`，不要把功能模块文案堆进 `epiphy-core`。
3. **专用服务端安全与零横向耦合**：
   - `common` 与 `server` 包的字节码严禁引用 `net.minecraft.client.*` 或 `com.mojang.blaze3d.*`；
   - 同级功能模块（`surface2d` / `fx3d` / `audio` / `worldops`）之间零直接引用，跨模块协同统一经 `:epiphy-api` 契约。
4. **Mixin 与注释纪律**：
   - 功能模块新增行为 Mixin 须经 `@V7Envelope` + `@EomNode` 纳入 EOM 托管（优先评估 Forge 原生事件）；
   - 核心实现注释如实说明前提与 `已知边界`，文档不使用夸张吹捧词或脱离五元组环境的裸耗时数字。
5. **变更留档、提交前硬门禁与 Commit 风格**：
   - 若替换、调整或移除既有公开行为，请在 [`docs/migration-ledger.md`](docs/migration-ledger.md) 追加一行记录；
   - 可通过 `./gradlew installGitHooks` 显式挂载 `.githooks/pre-commit`（不静默覆盖既有钩子配置；执行 `tools/EpiphyCommitGate.java`）：AI 协作者在每次修改工作树后均须按固定格式与双段身份写入 `.git/epiphy-audit/` 留档（`record --worktree` / `verify --worktree`），且在 `git commit` 前若检测到双语 `README` 契约失步、公开指令/配置/V7 能力/Studio 参数变更漏写文档、Markdown 断链/未闭合代码块/未完成占位词，或缺少匹配当前 `(HEAD, 暂存树)` 的固定格式留档记录，提交会被直接阻断；
   - Commit 信息建议采用双语格式：`<type> (<scope>) <中文说明> | <English description>`（如 `fix (surface2d) 修复世界平面遮挡判定 | Fix world-plane occlusion check`）。

---

## 5. Issue 提交原则与高质量 Bug 反馈规范

提交 Bug 反馈请统一使用 GitHub Issue 的 **Bug 反馈模板**（[`.github/ISSUE_TEMPLATE/bug_report.yml`](.github/ISSUE_TEMPLATE/bug_report.yml)），并遵守以下提交原则：

1. **高度整合包环境分流**：如果你是在魔改整合包中遇到问题，请**优先联系整合包作者**。本模组允许整合包通过外部配置文件与预设高度接管渲染与注入链，因包作者自定义编排导致的熔断、拦截或冲突，本仓库不予直接排查。
2. **拒绝纯截图反馈**：仅附带游戏画面截图、无任何有效定位信息的 Issue 将被直接关闭。
3. **必备排查附件**：
   - **完整日志文件**：提供完整的 `logs/latest.log` 或 `logs/debug.log`（禁止只截取报错的最后几行）；联机或专用服问题请**同时附上客户端与服务端日志**；
   - **受管快照**：在游戏内按默认热键 `Num Lock`（或通过游戏内 Mods 列表进入 Epiphy 配置）打开控制台，切至 **「注入拓扑」** 页，点击右上工具栏的 **「导出快照」** 或 **「复制 JSON」** 并随 Issue 提交（亦可补充 `/epiphy debug` 或 `epiphy-data/` 下的 `render-perf-report.md`、`eom-inspection-snapshot.json`）。
4. **偶发 / 无法稳定复现的异常**：请**务必在触发异常的当次游戏会话结束前**保留完整的 `latest.log` 与当时的受管快照（重启游戏会覆盖 `latest.log`）。没有当次现场记录的偶发问题无法定位。
5. **跨端转译与混合服务端核心处理说明**：使用 **Fabric Kilt 跨端转译** 或 **混合服务端核心（如 Mohist / Arclight / CatServer 等）** 导致的类加载与 Mixin 异常 Issue 会被接收，但**不会被优先修复**（大部分此类问题源于转译层或混合核心而非 Epiphy 组件本身）；提交时请注明**在纯 Forge 环境下是否可复现**。
6. **环境说明、旧版边界与隐私脱敏**：
   - 写明放入 `mods/` 的完整 JAR 文件名、**发版渠道**（`Release` / `RC` / `Beta` / `Alpha` / `Nightly Build`）、**安装形态**（`bundle` / `core-bus` / `core-lite` / 分模块，且不可同时安装两个底座），以及是否同时安装了 `KubeJS` / `ModernUI` / `Embeddium` / 光影（`Oculus` / `Iris` 及关闭光影对比）；
   - 历史纯 KubeJS 脚本旧版（`legacy-kubejs`）已正式 EOL 不予受理；通过 KubeJS 调用原生 Mod 接口、V7 清单或外部音频（`file:` / `server:`）触发的问题请附最小复现片段或音频格式/体积说明；
   - 上传日志与截图前请自行脱敏私服地址与本机敏感路径（控制台概览页内置「隐私遮罩」开关）。

---

## 6. 贡献授权与许可证说明（源码与美术资源）

### 6.1 源代码与文档贡献
- 向本仓库提交的源代码与文档默认依据 [`LICENSE.md`](LICENSE.md)（RAL-1.6 第 10.2 条）授予永久且不可撤销的开源许可；
- 在整合包中基于 KubeJS 调用本模组编写的下游 `.js` 胶水脚本，因其分发时天然明文可见，**无需额外声明许可证**。

### 6.2 美术资源贡献（Art Assets）与署名位置
依据 [`LICENSE.md`](LICENSE.md) 第 2.3 条、第 3.2 条、第 10.2 条与第 10.3 条，美术资源（贴图、图标、界面视觉素材、三维模型、动画、音效、音乐、字体、立绘与宣传图等）不自动纳入源代码开源授权：

- **单设「美术贡献者」署名位置**：项目会在 `README` 与发行署名中**单独开设「美术贡献者（Art Contributors）」栏位**，专门保留美术贡献者署名。
- **两档贡献授权（请在 PR 中明示选择）**：
  1. **默认授权模式（保留权利 + 不可撤销的项目生命周期受限授权）**：
     - 贡献者保留该美术资源的著作权与署名权；
     - 一经提交合并，即视为**在本项目生命周期内不可撤销地授权本项目及合规的修改版本 / 分叉（Fork）版本**在 RAL-1.6 第 3.2 条规定的**两类受限使用边界**（① 原样运行与整包分发；② 针对本作品的修改版本与分叉的竞争性开发）内使用该美术资源，并保留贡献者署名；
     - **另行书面授权归属**：在该默认模式下，任何超出上述两类受限边界的使用情形（适用“另行书面授权”时），**均须直接联系原贡献者取得书面授权**，项目组不代为越权授予。
  2. **可选宽授权模式（仅保留署名权或更大程度放弃权利）**：
     - 贡献者亦可在提交 PR 时**明示选择**「仅保留署名权」或更大程度地放弃 / 让渡财产性权利；
     - **另行书面授权归属**：选择该模式时，该美术资源针对超出受限边界情形的**另行书面授权管理权将转交至项目组**，由项目组统一受理与决定（仍严格保留贡献者署名）。

### 6.3 生态产出物（如界面预设）、拆包收费禁令与私人定制红线（已启用 `RAL-ECO-MC v1.0`）
本项目在发布声明中已由原始权利人依 [`LICENSE.md`](LICENSE.md) 第 6.5 条明示启用独立生态附加条款 **[`RAL-ECO-MC v1.0`](LICENSE-ECO-MC.md)**（是否启用附加条款由原始权利人在发布版本时决定，使用者、分叉者或再分发者不得擅自关闭；下游对自身独立原创部分可在不违背第一条基本原则前提下有条件附加条款；其他采用 RAL 1.6 的项目亦可不启用或自拟 ECO）。依据 [`LICENSE-ECO-MC.md`](LICENSE-ECO-MC.md) 与主协议第 6.6 条（基于向下传染机制与生效许可条件，遵循**实质重于形式**反规避总则，不越权主张对第三方原创内容的版权），基于本项目制作且依赖本模组功能运行的界面预设、视听预设等产出物须遵守以下商业边界：

1. **产出物开源与禁止直接盈利（含关联分拆与非现金对价）**：产出物的非美术部分适用 RAL-1.6 开源义务，**严禁作为主体直接收费**，严禁通过**关联公司/关联方分拆收费**，严禁提供**公开或可宣传的付费定制服务**，严禁设置**「要求捐赠后获取」**等付费墙。将收费转化为**积分、虚拟货币（或任意非法定货币）与会员权益**的同样属于付费行为（不作为交易主体时允许存在，但仍须遵守 RAL 全部原则）。
2. **严禁附属美术拆包解耦收费（及独立作品豁免边界）**：产出物涉及私人美术资源的，虽不纳入 RAL 开源且创作者可保留所有权利（向本项目提交时适用 §6.2 两档授权），但**同样不允许作为主体收费**；严禁采用**「预设免费、配套贴图/素材付费」**等解耦合、分别提供（含经关联主体分拆）的方式变相收费。**明确边界**：与 Epiphy 不存在实质依赖（不依赖本模组即可独立运行）的独立作品不受禁止捆绑或拆包美术收费条款约束。
3. **允许的间接盈利（防教程替代售卖）**：允许提供**付费使用教程**等间接教学服务，但**付费教程不得成为销售产出物的替代渠道**（不得借“买教程附赠专属完整预设”把成品产出物锁入付费墙）。
4. **仅限严苛条件的私人付费定制（须全部满足）**：
   - 不得以面向不特定公众持续招揽、经营或销售定制服务为目的，**仅允许基于特定委托关系开展一次性、非公开的有偿创作活动**；不得明示或暗示“接定制”，不得宣传，且不涉及以招揽定制为目的的公开宣传或演示视频（**单纯、非商业性的成果展示——不附带接单、报价或暗示承接定制——不属于宣传私人定制**）；
   - 不通过任何方式加密或设置技术锁；
   - 不涉及对本项目代码的私有更改（如只有某个私人改版的 Epiphy 组件才能加载）；
   - **不允许同一私人委托面向多位不同独立买家重复售卖**（禁止一稿多卖；允许单次委托中多人联合出资**合购**并共同受本条款约束）；
   - 原则上**仅限委托人（含合购方）个人使用**（严禁公开发售或二次转售）；**若定制者选择公开项目，或由使用者主观批量复制传播，均视为「公开项目」，须完整履行适用 RAL-1.6 开源、无门槛分发与禁止拆包收费等全部公开责任**；
   - 委托人（含合购方）须在委托过程中取得所含原创美术资源**依法可转让的全部著作财产权**（或在适用法域下取得等效财产权益买断）。
5. **第三方 IP 一票否决与同人二创强制署名（豁免正常风格借鉴）**：如果产出物**直接复制、改作、提取，或构成实质性相似地沿用了其他商业游戏、其他项目、第三方字体或音乐的受保护具体表达**，且**未获得原作者、开发组或版权方公司的明确授权**（**原开发者、项目方或版权方公司在其公开 EULA 或官方二创规范中明确允许二创项目 / Mod 盈利的情形除外**），则**禁止任何形式的付费定制（包括上述私人定制）**，并且必须显式署名为**「同人二创项目」**；**单纯对通用画风或美术风格的模仿与借鉴不在此限**（即使适用 EULA 例外，仍须遵守第 1–4 条关于开源、反拆包收费与私人定制的全部约束）。

### 6.4 项目盈利立场与捐赠归属
- 本项目**不以盈利作为第一目的**，但未禁止原作者或项目组在合规边界内取得收益；**原作者与项目组同样不得违背 RAL-1.6 核心商业原则**（不得以本项目作为主体直接盈利或独立转售）。
- **捐赠归属透明极简**：
  - **捐赠给个人**：捐给谁就归谁个人所有；
  - **捐赠给项目组**：全部用于项目推进（开发、测试、基础设施与维护），不作私下收益分配。
