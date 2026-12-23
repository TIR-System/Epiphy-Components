# Epiphy 审计与复核归档索引

<a id="audit-archive-index"></a>

仓库的共享审计与阶段复核报告按实际发生日期独立建档为 `docs/audit-YYYY-MM-DD.md`，不把某一次历史审计文件名固定为永久追加槽位。日常每次修改工作树或暂存提交后的操作留档保存在 Git 私有目录 `epiphy-audit/`（由 [`tools/EpiphyCommitGate.java`](../tools/EpiphyCommitGate.java) 生成与校验）。

## 共享审计文档固定头部格式

每份 `docs/audit-YYYY-MM-DD.md` 标题下方须写明五项溯源头：

```text
YYYY-MM-DD · <branch> · <base-commit> · <mod_version> · <工具宿主 / 模型或执行者身份>
```

保持历史观察作为基线，后续跨日复核与修复验收在对应日期的记录或索引中关联原编号，不涂改当时的原始观察结论。

## 归档目录

| 日期 | 文档 | 基线与执行者 | 范围与编号 |
| :--- | :--- | :--- | :--- |
| `2026-12-13` | [audit-2026-12-13.md](audit-2026-12-13.md) | `main` · `a49c593` / `5523f5d` / `b72b43e` · `OpenAI Codex（GPT-6）` | 初始用户体验与防御性安全静态审计（`P1-01..06`、`F01..05`、`U01..04`、`S01..04`、`D01..09`、`E01..03`）及生命周期/验证优先初始复核（`LC01..11`、`R01..05`） |
| `2026-12-14` | [audit-2026-12-14.md](audit-2026-12-14.md) | `main` · `b72b43e` (+ worktree) · `Google Antigravity / Antigravity Agent` | 门禁去字面化、只追加多角色留档、`WORKTREE`/`STAGED` 隔离、`stdio` 锁步防并发篡改、全作用域与默认 `.git/hooks` 保护及归档索引可达性核验；`R01..R03`/`R06..R12`（含动画与物理时钟域隔离、EOM `bindCombinators` 线性/零查找绑定与突变判别）审查及修复 |
| `2026-12-15` | [audit-2026-12-15.md](audit-2026-12-15.md) | `main` · `b72b43e` / `0462b1d` · `OpenAI Codex / GPT-6` · `Google Antigravity / Antigravity Agent` | `R13–R20` 草稿版本、时钟来源、分配测量与快照复用；通用内部 JVM 描述符门禁与注释/双语文档对齐 |
| `2026-12-16` | [audit-2026-12-16.md](audit-2026-12-16.md) | `main` · `0a8f12f` / `c84495e` · `Google Antigravity / Antigravity Agent` · `Codex / GPT-6` | `EngineeringCharterGuardTest` 按功能域 5 拆分、4 组历史字面量门禁退役留档、Bus 仲裁边界与组件自洽门禁、`EOM-STAGEA-01` 支配图/残余源 SCC 破环重构与白盒 `arbitrationTrace()`、独立 Bus 致命异常与 `.class` ABI 基线 |
| `2026-12-21` | [audit-2026-12-21.md](audit-2026-12-21.md) | `main` · `c84495e` · `Google Antigravity / Antigravity Agent` · `Codex / GPT-6` | 阶段收尾收敛：`/epiphy debug` 归回 `epiphy-core`、`BusMixinPanelContributor` 移除拓扑硬截断、统一语言包格式符规则、清理闲置 UI 状态、恢复遥测消费并验证容量与 EOM 交接、收敛跨模块 KubeJS 解包与 `ellipsize`、退役重复门禁并修复文档漂移 |
| `2026-12-23` | [audit-2026-12-23.md](audit-2026-12-23.md) | `main` · `807b0a8` · `Google Antigravity / Antigravity Agent` | 宪章补盲（防空壳写接口、并发不可变发布、单文件体量、远端 CI）、ASM 并发空窗与空壳写接口守卫（捕获并修复 `EomFastGate.boundEngines` 空窗）、`GateControls`/语言守卫预编译提速、`.github/workflows/ci.yml` 与 5 处高体量单体无损拆解（`ManagedClientDirectWindow`、`NativePermissionValve`、`WorldOpsScheduler`、`StudioPreviewCanvas`、`EpiphyControlPanelScreen`） |

## 开放与部分闭环项（显式置顶）

遵循工程宪章“未实现不得宣称完成”，以下为当前尚未完全闭环或仍待实机验证的审计/迁移项：

| 编号 | 状态 | 当前缺口与关闭条件 | 关联记录 |
| :--- | :--- | :--- | :--- |
| `MIG-GUI-004` | `OPEN` (`IN_PROGRESS`) | `epiphy-bus` CoreMod 脚本声明在拓扑视图中的独立呈现与取证方式，归属 `Stage C4` 收尾。 | [migration-ledger.md](migration-ledger.md) · [roadmap](next-stage-evolution-roadmap.md#25-轨道-a-分阶段推进表stage-c1--c4) |
| `HOST-VERIFY-01` | `PARTIAL` | 客户端实机五元组性能基线、Oculus/Iris 与 ModernUI 共存压测、大目录滚动体感及多人服真实区块异步加载/卸载并发压测（无头 JVM 测试无法替代实机核验）。 | [audit-2026-12-14.md](audit-2026-12-14.md) · [audit-2026-12-15.md](audit-2026-12-15.md) |

<details>
<summary><b>已闭环审计项索引（点击展开）</b></summary>

| 编号段 | 状态 | 关闭方式与自动化验证证据 | 关联记录 / 台账 |
| :--- | :--- | :--- | :--- |
| `P1-01..04` · `P2-01..02` · `LC04` | `RESOLVED` | WorldOps 扫描/写入/撤销状态机统一、`EpiphyCommitGate` Git 快照断链/锚点/公开契约/全作用域钩子保护与 `GateControls` 69 项对照通过。 | [audit-2026-12-13.md](audit-2026-12-13.md) · [audit-2026-12-14.md](audit-2026-12-14.md) · `MIG-WOPS-001` |
| `R01..R03` · `R06..R09` | `RESOLVED` | WorldOps 四内核 `setBlock` 布尔闭环、撤销日志独占准入状态机、分帧预算与 `PARTIAL_UNLOADED` 终态；Audio 标识符规范化与容量原子预判（`:epiphy-worldops:audit*`、`:epiphy-audio:auditAudioIdentifiers` 通过）。 | [audit-2026-12-14.md](audit-2026-12-14.md) · `MIG-WOPS-001` · `MIG-AUD-002` |
| `R10` · `R13` · `R14` · `R16` · `R19` | `RESOLVED` | Studio 私有临时文件 + 原子硬链接/跨进程 `FileLock` 独占发布、整文件字节 `SHA-256` 修订绑定、乐观锁条件保存与退出覆盖确认状态保留（`:epiphy-surface2d:auditDraftCopySafety` 通过）。 | [audit-2026-12-14.md](audit-2026-12-14.md) · [audit-2026-12-15.md](audit-2026-12-15.md) · `MIG-GUI-005` |
| `R11` | `RESOLVED` | EOM 冷路径预编译分组、`bindCombinators` / `executeBoundTopology`、前置 $O(K)$ 冲突校验与只读 `branchResults` 契约迁移（`:epiphy-object-model:auditTopologyPlan`、`EomPlanCompilerTest` 通过）。 | [audit-2026-12-14.md](audit-2026-12-14.md) · `MIG-EOM-003` |
| `R12` · `R15` · `R17` · `R18` | `RESOLVED` | Surface2D / FX3D 动画时钟与物理 CPU 计时域分离（ASM 控制流跨时钟域检查）、同步屏障并发切源压测、稳态 20,000 次采样 `0 B/call` 与致命 JVM `Error` 放行（`:epiphy-surface2d:auditSurfaceWindowFallback`、`:epiphy-fx3d:auditWindowFallback` 通过）。 | [audit-2026-12-14.md](audit-2026-12-14.md) · [audit-2026-12-15.md](audit-2026-12-15.md) |
| `R20` · `DOC-DRIFT-2026-12-15` | `RESOLVED` | 工作树校验单次快照与只追加多角色留档；通用内部 JVM 描述符门禁（`verifyInternalJvmTypeReferences`）、`EomWovenMarker`、`matchesScreenPattern` 收紧与双语文档对齐（commit `dcd373e`）。 | [audit-2026-12-15.md](audit-2026-12-15.md) · `dcd373e` |
| `EOM-STAGEA-01` · `GATE-SPLIT-2026-12-16` | `RESOLVED` | `EomPlanCompiler` 阶段 A 分离支配方向与双向互斥，按剩余图的源 SCC 破环并输出 `arbitrationTrace()`（含 4,096 种四节点护盾图）；巨型门禁按 5 域拆分并退役 4 组历史字面量补偿检查；按[门禁证据范围](verification-first.md#审查门禁的证据范围)复核 Bus 仲裁、组件自洽、异常传播与公开 ABI 基线。 | [audit-2026-12-16.md](audit-2026-12-16.md) · [next-stage-evolution-roadmap.md](next-stage-evolution-roadmap.md) |
| `PHASE-CLOSE-2026-12-21` | `RESOLVED` | `/epiphy debug` 迁回 `epiphy-core` 恢复 `core-lite` 自洽与 Bus 边界；`BusMixinPanelContributor` 去除 24/26/32 硬截断；统一语言包格式符门禁；修复 EOM 交接、解禁重提和遥测容量竞争并收敛 5 模块 KubeJS 解包与 4 处 `ellipsize`；退役 5 组过时/重复门禁并修正文档归属漂移。 | [audit-2026-12-21.md](audit-2026-12-21.md) |

</details>
