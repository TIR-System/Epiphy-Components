# 验证优先与自动审查

## 先确认旧实现为什么失败

微小排版改动只复核差异、链接和保留信息。局部修复先复现再回归。涉及状态、时间、并发、跨模块或数据时，先找出丢失的上下文，沿同一契约抽查不同输入、失败分支及相邻消费者。遇到独立根因另行记录。研究用可证伪假设，重构用行为基线，性能优化用同环境对照。

- **Red** 在原实现上运行，确认到达目标行为并由预期断言失败。新符号不存在或环境启动失败不计入。只有验证旧消费者编译兼容时，相关编译错误才是目标证据。
- **Control** 使用正常路径、错误变体、合理等价实现和无关场景，并故意破坏关键行为（如用固定常量或换一种数据结构写法重现同类退化）确认审查能够识别错误、不会假阳性放行。预期独立于被测算法。检查不应依赖示例类名、特定 API 方法名、文案或固定实现形式。
- **Green** 保留相同契约再修生产实现，复测邻近边界。若缺少可自动化的观察点，记录人工步骤、旧结果及未验证项。审查工具本身也遵循这个顺序。

## 运行

在仓库根目录用 JDK 17。命令以 Gradle Wrapper 为例。

```text
java -Dfile.encoding=UTF-8 tools/EpiphyCommitGate.java scan
./gradlew gateControls
./gradlew check build
./gradlew auditBehavior --continue
```

- `scan` 读取 Git 暂存树，未暂存修改不参与。检查 Markdown、相对链接、章节、语言键和常用格式参数。源码数只表示清单数量。全量扫描遇到历史问题也返回非零。提交检查对未改文件的原有同一问题去重，仍检查未改页面指向被改目标的新断链。链接检查支持普通行内链接、常用 ATX 标题和显式锚点，不模拟完整 GitHub 渲染。入口被整体删掉时仍需以用户任务复核。
- `gateControls` 在一次性 Git 仓库运行，接入 Core 的 check。初次对照旧门禁，未入库文件、跨页和页内失效章节、既有测试改写和替换删除共五个反例被错误放行。保留暂存独有文件、合法改名、围栏、重复标题及翻译参数换序的放行对照。
- `auditBehavior --continue` 单独运行真实调度器、存储、执行计划与渲染窗口回退，发现问题时任务失败。可分别运行 `:epiphy-object-model:auditTopologyPlan`、`:epiphy-object-model:auditStageAArbitration`、`:epiphy-fx3d:auditWindowFallback`、`:epiphy-surface2d:auditSurfaceWindowFallback`、`:epiphy-surface2d:auditDraftCopySafety`、`:epiphy-audio:auditAudioReplacement`、`:epiphy-audio:auditAudioIdentifiers`、`:epiphy-worldops:auditStructureBudget`、`:epiphy-worldops:auditUndoAdmission`、`:epiphy-worldops:auditKernelWriteContract` 和 `:epiphy-worldops:auditSchedulerCompletion`。上述十一项已保持原断言不变完成修复，并挂入对应子模块的 `check` 常规回归。

## 修改既有测试

运行已有的 `record` 命令时，修改或删除 src/test 下原有 Java、Kotlin 文件须增加以下参数。单纯新增测试无需此声明。

- 保持契约时，增加 `--test-contract preserved --reason "说明等价性及保留的场景"`。
- 改变预期、阈值、断言、替身边界或删除场景时，增加 `--test-contract changed --previous "原契约及依据" --reason "修改原因、影响范围和决策依据" --replacement "新契约及保留能力" --evidence "替代验证与实际结果"`。

提交钩子对同一基线与暂存树复核本地记录，每次修改工作树后亦须通过 `record --worktree` 与 `verify --worktree` 按固定格式和明确身份留档。字段存在不能证明声明属实，审查者应对照真实差异。现有 Git 集成测试只为正例补充 preserved 参数，DemoTest 仅增加辅助函数，原有断言和负例不变。历次问题与修复证据见[审计归档索引](audits.md)。

## 组件组合验收

按[组件自洽与涌现式组合](design-philosophy.md#组件自洽与涌现式组合)先写明承诺的结果和可选的使用方式。固定底座、权限与输入，分别验证以下情形。

| 验证情形 | 验收条件 |
| --- | --- |
| 仅 A、仅 B | 各自独立完成本职任务，保留结果、错误反馈与恢复路径 |
| A + B，未安装 C | A、B 及二者组合产生的新能力均完整可用 |
| A + B，C 已安装但未选作组合能力 | 允许直接使用 C 提供联动。撤去 C 后复验原任务，只有联动方式可以消失 |
| 明确承诺包含 C 的结果 | 必须显式选入 C。缺少 C 时说明缺项，不能把部分结果当作完整成功 |

用同一 GUI 调用做对照。额外显示进度应放行。若作业必须等待 GUI 回调才能完成，或只能在该 GUI 中获知结果，应拦截。若 GUI 本身就是请求的成果，则按显式三方组合验收。

现有编译与装配检查约束依赖的实现方式。直接使用能力不要求建立强制编译依赖。仅凭调用图中的一条边无法区分联动与必需能力。

## 可选模块的生产依赖

运行 `./gradlew :epiphy-bundle:verifyModuleDependencies` 可单独检查生产源集的编译、运行和注解处理配置，常规 `check build` 也会执行。检查包含继承而来的 Gradle 项目依赖。文件形式的类目录、反射和运行期动态加载不在此检查范围内。保留原有字节码与装配验证。是否符合产品定位仍由维护者依据[开发原则](engineering-lifecycle-proposal.md#产品边界与开发过程)判断。

复验时在仓库根目录执行以下命令。脚本仅为本次 Gradle 调用添加一条经自定义配置继承的依赖，不修改项目文件。

```sh
./gradlew -I tools/module-boundary-control.gradle -Dprobe=runtimeOnly :epiphy-bundle:verifyModuleDependencies
```

旧装配门禁在该场景通过。新检查应报告 `:epiphy-audio:runtimeClasspath -> :epiphy-worldops`。改用 `-Dprobe=compileOnly` 应报告相同方向的 compileClasspath。改用 `-Dprobe=testImplementation` 应通过。无关构建错误不能充当负例。

## 交接入口验证

提交门禁和全树扫描从 CONTRIBUTING.md、AGENTS.md、README-LLM.md 检查能否经仓库内 Markdown 正文链接到达唯一带有 `engineering-handoff` 标记的[交接页](engineering-lifecycle-proposal.md#engineering-handoff)。移动页面时保留标记并更新引用。支持中间索引。图片、代码块和外部网址不提供导航证据。对照见 [GateControls](../tools/GateControls.java)。

链接可达只验证导航。保留标记却删掉依据仍需人工或 AI 根据交接页逐项复核。修改门禁的对照仅增加新情形，原有断链、测试契约与翻译断言保持不变。

## 复发问题的二次验证

按[宪章 §9](../.agent/rules/epiphy-engineering-charter.md#9-缺陷驱动的验证优先原则)记录失败条件和对照。运行 `./gradlew auditBehavior --continue`，随后运行 `./gradlew check build`。Studio 使用可控发布间隙插入另一笔写入。两套渲染审查使用[共享字节码分析器](../tools/clock-tests/dev/epiphy/verification/ClockDomains.java)检查时钟来源，并分别测量各自引擎。实际覆盖范围见[复核记录](audit-2026-12-15.md)。

## 门禁复核与退役

收尾时对本轮新增或显著变更的检查逐项追问。保护的契约还存在吗？换一种实现还能判断吗？能区分错误变体与合法对照吗？运行、维护和误报代价如何？能由更靠近错误源头的机制承担吗？

| 判断 | 处理 |
| --- | --- |
| 保护用户行为、架构边界或高风险不变量 | 保留独立验证。实现重写后仍从真实入口复验 |
| 为旧实现缺陷增加的补偿检查 | 先修责任层。再证明原错误已无法构造或能被替代机制识别 |
| 多项规则似乎重复 | 比较实际检出的错误集合、运行环境与独立性。保留各自独有的判别能力 |
| 临时迁移限制或功能已退役 | 核实结束条件、消费者迁移和公开承诺，按需更新迁移台账 |

先在旧机制上确认历史反例，再对替代机制运行原反例、等价错误变体和应放行场景。若类型系统已排除错误，给出合法构造路径及被拒绝的非法构造对照，确认失败确实源于目标约束。若契约随功能正式终止，验证迁移结果与剩余入口。记录依据后再移除失去独立价值的检查，重新执行相关回归和全仓验证。

## 审查门禁的证据范围

- **仲裁**。运行 `:epiphy-object-model:auditStageAArbitration`。检查胜者彼此兼容、淘汰依据仍在场，另用无环对照验证护盾优先级。覆盖三节点排列、删除节点后分裂的环和四节点有向护盾图。
- **Bus**。运行 `:epiphy-bus:test` 和 `:epiphy-core:test`。所有权检查与派发检查分别验证。Bus 可以过滤提交的步骤并转发。对创建业务步骤、通过助手方法发起派发、直接调用执行器分别设置反例。检查覆盖编译后可见的调用和方法引用，反射与运行期生成代码仍需审查。
- **联动**。V7 矩阵切换提供方和执行器，核对 EOM 处理器、原方法、HUD 派发、撤销与缺失能力拒绝。HUD 用记录执行器观察派发。Surface2D 的 Studio 测试在同一编辑会话中撤下媒体宿主，核对参数保存和目标预览，再接回宿主验证实时调制恢复。真实客户端渲染仍需 Surface2D 专项验证。
- **致命异常**。核对扫描到的包。对于覆盖的异常处理器，逐类跟踪原异常到重抛点。建议先重抛致命错误，再执行恢复逻辑。无法证明的复杂分支会要求复核。编译器生成的枚举映射表允许处理缺失枚举字段。
- **公开二进制契约**。`:epiphy-core:test` 对比 API 和 EOM 编译产物与 [已审阅基线](../epiphy-core/src/test/resources/public-api.abi)。差异包括新增。核对 `epiphy-core/build/public-api.abi` 中的候选变更，说明兼容影响及迁移方案后方可随同更新基线。测试不会覆盖基线。该记录始于内部自构建版本，不代表公开发版承诺。

## 等价操作序列

涉及多个入口或跨生命周期的状态变更时，先写下业务终态、应保留的历史以及可观察结果。用一条直达路径和一条经过交接、撤回或重试的路径到达同一终态。分别对照独立预期，再比较消费者看到的结果。失败后再执行一次合法操作，确认旧状态仍可用。另选一条终态确实不同的路径，防止把应保留的历史抹平。

例如 `DefaultEomEngineTransactionTest` 比较先注册后接管、先接管后注册、解绑回退和并发交错。检查槽位、顺序秩、两种重定向以及故障计数。通过只导出计划的第三方 SPI 验证默认引擎以外的入口。重选同一发布者保留故障，新发布者不继承旧故障。执行 `:epiphy-object-model:check`、`:epiphy-core:test`、`:epiphy-bus:test` 覆盖引擎、遥测容量与解禁后重新提交。纯文案变动无须构造状态机测试。

- **并发空窗与空壳写接口字节码守卫**。`BytecodeSafetyGuardTest` 在扫描生产 `.class` 前先用合成正反例验证判别力：检查同一可达路径对同一共享字段级并发容器（`ConcurrentHashMap` / `CopyOnWriteArrayList` / `CopyOnWriteArraySet`）执行 `clear()` 后再填充的空窗写法，同时放行独立局部容器、互斥分支或不可变快照替换。局部变量引用共享字段时仍需追踪；拦截 `CoreKernelBridge` 写入门面退化为无副作用空方法体，并由 `CoreInfrastructureRobustnessTest` 补齐写入到诊断消费者的端到端断言。

## 在远端复核提交范围

普通 `scan` 检查整棵暂存树。CI 对推送前的提交或 PR 目标提交执行 `scan --base <完整提交号>`，比较该基线和检出结果，并复用文档、代码、测试完整性校验。本地预演用 `scan --worktree --base <完整提交号>`。基线无法解析或全零时停止，首次建分支需单独确定可信比较点。

修改或删除原有测试时，在 `docs/` 下随变更追加完整的 Markdown 围栏代码块，语言标记为 `epiphy-contract`。块中每行一个字段，使用英文冒号分隔。等价修改写 `test-contract: preserved` 和 `reason`。变更契约使用 `test-contract: changed`，另写 `previous`、`reason`、`replacement`、`evidence`。见[实际记录](audit-2026-12-23.md)。远端只接受本次差异中新增加的完整块，不读取本地私有留档。审查者仍需确认说明覆盖所有变动。

## 组合行为的证据边界

并发集合检查先筛选候选类，再用 ASM 追踪当前实例及静态字段、构造赋值、局部别名、控制流和同类助手摘要。可达路径是保守近似，无法证明任意谓词、反射、跨类调用或运行期锁保护。用并发发布和消费者测试覆盖关键路径。写接口筛查只拦截明显空壳，遥测必须从诊断端读回正确通道和数值，并验证复位后能重新写入。
