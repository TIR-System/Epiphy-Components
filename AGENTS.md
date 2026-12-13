# AGENTS.md — Epiphy 仓库 AI 协作入口宪章

> 本仓库的工作入口为 [Epiphy 工程技能](.agents/skills/epiphy-engineering/SKILL.md)。接手前完整阅读技能与[工程宪章](.agent/rules/epiphy-engineering-charter.md)。跨模块契约见 README-LLM.md 和 docs/control-bus-architecture-proposal.md。

## 1. 交付责任

按用户入口验收。说明做了什么、删除或替换了什么、未完成和未验证什么。仅审计时保持只读。不得用空壳、样例输出或弱化回归检查冒充完成。历史问题见[用户与安全审计](docs/audit-2026-12-13.md)。

每次提交前依照[本机留档规程](.agents/skills/epiphy-engineering/references/commit.md)记录 AI 身份或人工参与情况、差异和验收证据。未经授权不提交。门禁改动需正反例和独立复核。

## 2. 必跑验证门禁

每次完成修改后，在仓库根目录执行：

```bash
./gradlew check build
```

确保以下自动化门禁通过：
- `epiphy-api:test`：通用薄契约层（V7 声明式基座、`PureDataGuard` 严格 `String` 白名单、物理量纲、`PanelAndV7ExporterTest`、`ControlBusSpi` 与 `BusTextCatalog` 跨模块文本拼合、确定性数学与安全二进制线原语）校验；
- `epiphy-object-model:test` (`EomPlanCompilerTest`、`EomMixinApAndWeaverTest`、`EomInspectionSnapshotTest`)：独立纯 Java 17 零前置内核层（Epiphyllum oxypetalum [昙] / `EOM`）五档准入仲裁、Kahn DAG 拓扑、跨环境检视快照 JSON 导出、`@V7Envelope` / `@EomNode` 编译期注解处理、方法级 `slotId` 织入与故障自动熔断单测；
- `epiphy-core:test` (`EngineeringCharterGuardTest`)：动态反向案例隔离、反自夸词表拦截、全模块关键类边界说明检查、Mixin 排他注解与 EOM 兜底守卫、**GUI 纯基座零越界与 `PanelTheme` 令牌/`render()` 纯只读守卫、`PureDataGuard` 零 `ConsString` 污染守卫、`migration-ledger.md` 完整性守卫、反硬编码单语提示守卫、分模块双语词表自治对齐守卫及反脚本化热路径守卫**；
- `epiphy-core:test` (`ClientSubsystemsRegressionTest`、`BytecodeSafetyGuardTest`、`CoreInfrastructureRobustnessTest`)：客户端着色器/栈水位回归、全服唯一 `NativeBlockTrackerService` 共享方块追踪回归、Dedicated Server 字节码隔离、`withDirectCore` 无装箱字节码校验、`core-bus` 握手故障 `FAULT_QUARANTINED` 隔离回滚与外置存储/日志故障注入测试；
- `epiphy-bus:test`：原生权限阀（三态作用域、防回滚撤销墓碑、`namegrant` 二次确认、真实调用源甄别、双语本地化反馈）、控制总线治理与 `IMixinConfig.getTargets()` 反向审计单测；
- `epiphy-surface2d:test` (`ControlPanelViewModelTest` / `Surface2DModuleRegressionTest` / `StudioAndOverviewTest`)、`epiphy-fx3d:test`、`epiphy-audio:test` & `epiphy-worldops:test` (`WorldOpsModuleRegressionTest` / `WorldOpsStudioConsumerTest`)：控制面板纯基座状态机与裁剪栈回归、独立 `EpiphyStudioScreen` 8 能力双向导出与草稿校验、2D/3D/空间音频/纯服务端空间批处理独立模块回归、V7 模板预编译与强类型绑定、自定义着色器填充、音频二进制帧编解码与 Dedicated Server 安全校验；
- `verifyNoBundledKotlin` / `verifySurface2DJar` / `verifyFx3DJar` / `verifyAudioJar` / `verifyWorldOpsJar` / `verifyBusJar` / `verifyModularArchitectureAndBundle`：非空基数防空转字节码边界扫描、`epiphy-api` 薄契约纯度检查、`epiphy-object-model` 纯 Java 17 零前置独立产物校验、反碎片化模块归属检查、无 Kotlin 运行时重复打包、JPMS 零分裂包、编译依赖倒置以及 `core-bus` / `core-lite` / `bundle` 装配校验。
