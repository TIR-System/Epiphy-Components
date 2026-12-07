# 贡献与发布生命周期指南 (`CONTRIBUTING.md`)

> **许可证声明 (License)**：本文件及向本仓库提交的代码/文档适用 [`LICENSE.md`](LICENSE.md)（RAL-1.6 / 相互开源署名许可证 1.6）。  
> **快速关联**：[项目总览 (`README.md`)](README.md) · [English README](README_EN.md) · [下一阶段演进总纲](docs/next-stage-evolution-roadmap.md) · [AI 协作宪章 (`AGENTS.md`)](AGENTS.md) · [工程宪章](.agent/rules/epiphy-engineering-charter.md)

欢迎参与 **Epiphy** 的开发、测试、翻译与反馈。本指南用尽量短的篇幅说明项目的演进节奏、发版渠道、协作边界与本地门禁避坑点，帮助你以最低摩擦参与进来。

---

## 1. 开发生命周期与协作模型

1. **风险驱动的演进式迭代（轻量螺旋 + 主干开发）**：
   - 本项目不采用僵化的瀑布排期或固定 Sprint；需求与架构会随实机体验、性能实测与生态反馈持续演进。
   - 每一轮推进按 **「明确意图与边界 ➔ 识别技术风险 ➔ 小步可编译增量 + 自动化门禁 ➔ 复盘归档」** 滚动前进，并依托自动化单测与字节码门禁保证架构不失控。
2. **主干与分支策略**：
   - **`main`**：唯一活跃开发主干（Trunk-Based），所有常规开发、Bug 修复与功能演进均合入 `main`，发版通过 Git Tag 标记；不维护长期 `develop` 分支。
   - **跨 Minecraft 大版本分支（未来按需）**：后续适配如 1.21+ 等跨代 MC 版本时，再按版本切出独立维护分支（如 `mc-1.20.1`）。
   - **`legacy-kubejs`（已归档 EOL）**：纯 KubeJS 脚本格式实现组件本体的历史封版分支（Tag `v6.3.0-kubejs-eol`），不再维护。
3. **决策机制（BDFL + 开放协作）**：
   - 欢迎社区通过 Issue、反馈和 PR 共同完善项目；同时项目仍处于活跃演进期，核心架构、协议边界与视觉方向由项目作者最终拍板。

---

## 2. 三轨发版渠道与稳定度分级

### 2.1 发版渠道划分

| 渠道标识 | 版本号 / Tag 格式 | 目标受众 | 准出门禁与质量基线 | 兼容性与数据承诺 |
| :--- | :--- | :--- | :--- | :--- |
| **`release-stable`**<br>*(稳定版)* | `X.Y.Z`<br>Tag `vX.Y.Z`<br>*(GitHub Release)* | 普通玩家、公开整合包、生产服务器 | 全仓 `./gradlew check build` 通过；核心路径实机核验通过；破坏性变更已记入 [`docs/migration-ledger.md`](docs/migration-ledger.md) | 对**稳定面 (`Stable`)** 公开契约与外置数据保持向后兼容；破坏性变更仅在主版本变更时出现并附迁移说明 |
| **`RC-pre`**<br>*(开发预览 / 候选版)* | `X.Y.Z-rc.N` 或 `X.Y.Z-pre.N`<br>Tag `vX.Y.Z-rc.N`<br>*(GitHub Pre-release)* | 尝鲜整合包作者、协助验真的玩家、贡献者 | 全仓 `./gradlew check build` 通过；面向大阶段节点（如新 Studio、新 GUI 接管预览）收集社区反馈 | **稳定面**尽量保持兼容；**实验面 (`Experimental`)** 允许按反馈微调甚至改写，建议升级前备份 `epiphy-data/` |
| **`dev-Nightly Build`**<br>*(测试 / 每日构建)* | `X.Y.Z-dev.<YYYYMMDD>.<shortsha>`<br>*(CI 产物 / 滚动测试包)* | 开发者、高阶测试者 | 随 `main` 主干推进自动产出，仅要求当前提交编译通过且基础门禁为绿 | **无兼容性与存档可读承诺**；可能包含未收敛的实验功能与中间结构改动，使用前请务必备份存档与 `epiphy-data/` |

### 2.2 能力稳定度分级

为了让下游使用者明确哪些接口可以放心长期依赖、哪些模块仍在快速打磨，仓库能力分为三档：

- **稳定面 (`Stable`)**：`V7` 基础声明式协议、`epiphy-api` 公开契约、`epiphy-core` 外置存储布局、以及**通过 KubeJS 调用原生 Mod 的受控网关（`EpiphyNative` / `EpiphyControlBus` / V7）**——其中通过 KubeJS 调用原生 Mod 功能为**长期受支持、欢迎贡献与反馈**的用法（除非未来 KubeJS 本身不再作为新版 MC 的主流脚本工具）。
- **实验面 (`Experimental`)**：尚在迭代验证中的新特性（例如规划中的全域 2D GUI 安全接管、EOM 行为类编译器新前端等），文档与配置项中会显式标注；在升格为稳定面前，允许在 `dev-Nightly Build` 与 `RC-pre` 阶段调整。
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
| 控制总线、三态权限阀、`/epiphy` 指令、外部 Mixin 审计 | `epiphy-bus/src/main/` |
| 2D 平面合成、富文本、FBO、控制台界面与 Studio | `epiphy-surface2d/` |
| 3D 物品图层与世界空间特效 | `epiphy-fx3d/` |
| 3D 空间音频、多格式流式解码与 OpenAL 控制 | `epiphy-audio/` |
| 纯服务端分帧空间批处理、结构放置与撤销回滚 | `epiphy-worldops/`（纯服务端，零 Mixin、零反射） |

### 4.2 本地构建与验证命令

- 环境要求：**JDK 17**（Gradle 自动使用仓库内的 Wrapper）。
- 提交 PR 前请至少在根目录运行：

```bash
./gradlew check build
```
*(Windows PowerShell 使用 `.\gradlew.bat check build`)*

### 4.3 避坑：`./gradlew check` 自动守护的 5 条硬红线

本仓库将核心工程红线写进了自动化测试（`EngineeringCharterGuardTest`、`BytecodeSafetyGuardTest`、`verifyModularArchitectureAndBundle`），提前看这 5 条可省去大部分来回修改：

1. **编码与许可证头**：全部文本文件使用 **无 BOM 的 UTF-8**；新增 `.kt` / `.java` 源码文件首行保留标准 RAL-1.6 许可证注释头。
2. **双语本地化与单职责归属**：玩家可见文案严禁源码硬编码单语，必须同步维护对应模块自己的 `assets/<modid>/lang/zh_cn.json` 与 `en_us.json`，不要把功能模块文案堆进 `epiphy-core`。
3. **专用服务端安全与零横向耦合**：
   - `common` 与 `server` 包的字节码严禁引用 `net.minecraft.client.*` 或 `com.mojang.blaze3d.*`；
   - 同级功能模块（`surface2d` / `fx3d` / `audio` / `worldops`）之间零直接引用，跨模块协同统一经 `:epiphy-api` 契约。
4. **Mixin 与注释纪律**：
   - 功能模块新增行为 Mixin 须经 `@V7Envelope` + `@EomNode` 纳入 EOM 托管（优先评估 Forge 原生事件）；
   - 核心实现注释如实说明前提与 `已知边界`，文档不使用夸张吹捧词或脱离五元组环境的裸耗时数字。
5. **变更留档与 Commit 风格**：
   - 若替换、调整或移除既有公开行为，请在 [`docs/migration-ledger.md`](docs/migration-ledger.md) 追加一行记录；
   - Commit 信息建议采用双语格式：`<type> (<scope>) <中文说明> | <English description>`（如 `fix (surface2d) 修复世界平面遮挡判定 | Fix world-plane occlusion check`）。

---

## 5. 如何提交高质量的 Bug 反馈

使用 GitHub Issue 的 **Bug 反馈模板**，并尽量附带以下三项信息之一，能极大加快排查：
1. 完整 `logs/latest.log`（或崩溃报告 `crash-reports/*.txt`）；
2. 游戏内执行 `/epiphy debug` 或从控制台导出的 `epiphy-data/` 诊断文件（如 `render-perf-report.md`、`eom-inspection-snapshot.json`）；
3. 明确注明当前使用的**发版渠道**（`release-stable` / `RC-pre` / `dev-Nightly Build`）、**安装形态**（`bundle` / `core-bus` / `core-lite` / 分模块）及是否同时安装了 `KubeJS` / `ModernUI` / 光影（`Oculus` / `Iris`）。

---

## 6. 许可证补充说明

- 向本仓库提交的代码与文档默认按 [`LICENSE.md`](LICENSE.md)（RAL-1.6）授权；
- 在整合包中基于 KubeJS 调用本模组编写的下游 `.js` 胶水脚本，因其分发时天然明文可见，**无需额外声明许可证**。
