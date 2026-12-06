# Epiphy 移植与重构能力变更留档台账 (Migration & Refactor Ledger)

> **制度依据**：[`.agent/rules/epiphy-engineering-charter.md`](../.agent/rules/epiphy-engineering-charter.md) §6.4。  
> **许可证声明 (License)**：本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)。  
> **强制门禁**：`EngineeringCharterGuardTest` 每次执行 `./gradlew check` 时强制校验本台账的表格结构与字段完整性。  
> **状态取值**：`VERIFIED`（已对齐恢复或完成替代并通过测试）、`APPROVED_REMOVED`（经审查批准永久移除）、`IN_PROGRESS`（正在恢复/重构中）。

| ID | 来源模块 | 变更类型 | 原形态 | 新形态/替代方案 | 原因 | 审查状态 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| MIG-GUI-004 | epiphy-bus | CHANGED | Mixin 面板主动加载目标类并将 CoreMod 脚本声明列为宿主类 | 只查询 Mixin 配置及可见元数据，脚本声明等待独立呈现 | 维持宿主类加载时机及目标类字段含义 | IN_PROGRESS |
| MIG-GUI-005 | epiphy-api / epiphy-surface2d | CHANGED | Studio 缺省将 V7 运行步骤复用为 define 导出并假定各格式均可用 | 各模块提供能由对应入口消费的文本，空文本表示格式不可用 | 预设和运行步骤遵循不同 V7 结构，方块绑定没有对应扁平指令入口 | IN_PROGRESS |
| MIG-CMD-001 | `epiphy-surface2d` | CHANGED | 旧 JS `/epiphy danmaku self/player/here/pos/stop/clear/help` 与 `DANMAKU_SPEC_SCHEMA` 扁平参数 | 迁入 `/epiphy surface2d`（保留 `/epiphy danmaku` 别名），全量接入 `V7FlatSpecParser` 无包裹 V7 扁平语法、热更新 `patch` 与 Brigadier 实时补全 | 原生移植初版仅保留简陋 `push/clear/status`，现已按 V7 扁平契约完整恢复并增强 | VERIFIED |
| MIG-CMD-002 | `epiphy-audio` | CHANGED | 旧 JS `/epiphy audio play/follow/at/pos/dim/all/update/stop/stoptag/stopall/stopsound/stopfor/list/info/help` 与扁平参数 | 迁入原生 `AudioCommands`，统一经 `V7FlatSpecParser` 支持全部播放/锚点/热更新/停止/可点击列表/详情查询与多格式音源 | 原生移植初版丢失热更新、按 key 停止与全量声场参数，现已完整恢复并增强 | VERIFIED |
| MIG-CMD-003 | `epiphy-fx3d` | CHANGED | 旧 JS `/epiphy fx3d here/pos/preset/presets/stop/clear/help` | 迁入原生 `Fx3DCommands`，支持 `here/pos/preset/presets/stop/clear/status/help` 与 V7 扁平参数覆写 | 原生移植初版丢失预设查询/触发、跨坐标广播与渐隐停止，现已完整恢复并增强 | VERIFIED |
| MIG-CMD-004 | `epiphy-bus` | CHANGED | 旧 JS `/epiphy debug renderperf` 与各模块 `/epiphy <module> help` | 恢复 `debug renderperf` 并在 `EpiphySubcommandRegistry` / `NativePermissionValve` 统一挂载每模块 `help`、无参自动帮助、参数速查与 Tab 补全 | 移植时遗漏 `renderperf` 与模块子级 `help`，现已统一由基座自动装配 | VERIFIED |
| MIG-AUD-001 | `epiphy-audio` | REPLACED | 仅支持原版资源包 `sounds.json` 中的 `.ogg` 音轨 | 扩展 `file:`（客户端本地）与 `server:`（经 `epiphy-core` 显式资产下放底座 SHA-256 分片同步），支持 `.wav`/`.ogg`/`.mp3`/`.flac` 后台解码接入 OpenAL 3D | 满足本地多格式音频与服务端显式下放需求，且资产传输归属基座防碎片化 | VERIFIED |
| MIG-GUI-001 | `epiphy-surface2d` | CHANGED | `epiphy-surface2d` 模组配置按钮仅打开 `epiphy-core` 单列表 `EpiphyConfigScreen`，无引导、EOM 拓扑或实时调试视口 | 安装 `epiphy-surface2d` 时升级为 `EpiphyControlPanelScreen`（含新手引导、Core/Surface2D 单一事实源控制、纯 Java EOM 注入点拓扑检视与调试/2D 动效预览窗，亦可通过 `/epiphy surface2d panel` 或快捷键呼出）；未安装 `epiphy-surface2d` 时保留 `EpiphyConfigScreen` 兜底 | 建立统一模块化 GUI 平台底座并消除重复配置注册 | VERIFIED |
| MIG-GUI-002 | `epiphy-surface2d` | CHANGED | 控制面板默认呼出快捷键为 `F8`，且仅通过常规 Tick 轮询 `consumeClick()` | 默认呼出快捷键改为小键盘 `Num Lock`（`GLFW_KEY_NUM_LOCK`，配 `KeyConflictContext.IN_GAME`），并增加 `InputEvent.Key` 直通匹配处理 | 避免与常用功能键冲突并修复 Windows 下小键盘 `Num Lock` 及同键冲突导致按压丢失的问题 | VERIFIED |
| MIG-GUI-003 | `epiphy-api` / `epiphy-surface2d` | CHANGED | `epiphy-surface2d` 面板视图内直接读取 `EomInspectionSnapshot`、`Mixins.getConfigs`、`debugHub` 与其他模块钩子文案 | 收敛 `epiphy-surface2d` 为纯 GUI 渲染基座；由 `epiphy-core`、`epiphy-bus` 与各功能模块在各自内部实现 `dev.epiphy.api.panel.*` 贡献接口做可选连接 | 严格执行单职责归属红线，杜绝 GUI 基座越界承载其他模块的业务内容与文案 | VERIFIED |
| MIG-GUI-006 | epiphy-api / epiphy-bus / epiphy-surface2d | CHANGED | 全景只取部分宿主并折叠低连接度节点，明细徽标文本参与 UI 分类 | 全景保留来源、宿主及连线，缩放只控制绘制细节。面板贡献器用明细字段声明高亮与本地化键，`PanelTopologyGraphView` 的明细参数位于末尾。旧二进制贡献器需重新编译 | 全景信息完整，展示与业务语义分离 | VERIFIED |
| MIG-EOM-001 | epiphy-object-model / epiphy-core | CHANGED | 槽位复位可清除单位撤销，游戏内共存面板独立读取槽状态 | 按治理撤销与运行故障分别维护准入状态。游戏内与离线导出共享 `eom.inspect@1` 新增的 `managedHooks` 字段 | 复位保持治理授权边界，统一挂钩标识与槽位证据 | VERIFIED |
| MIG-V7-001 | epiphy-api / epiphy-audio | CHANGED | 静态目标规则部分由运行时白名单判断，音频绑定的必填声音字段到派发时才检查 | 目标类型和必填字段组写入 `V7OperationRule`。音频绑定声明应具有非空的 `sound` 或 `soundId` | 预检与实际加载共用操作语义 | VERIFIED |
| MIG-SEC-001 | `epiphy-core` / `epiphy-bus` | CHANGED | `EpiphyControlBus` 裸实例可覆盖受限网关、`openRawJsonStore` 无路径边界、专用服 `CHEATS` 放行 0 级玩家、`AtomicJsonStore` 隔离锁仅存内存 | 收口为 `KubeJsControlBusGateway`、强制目录沙盒与盘符校验、专用服 `CHEATS` 鉴权及内建子命令切换 `PermissionPolicy.AUTHORIZED`、持久化 `.corrupt.lock` 隔离标记 | 封堵沙盒逃逸、提权与重启清空撤销墓碑风险 | VERIFIED |
| MIG-V7-002 | `epiphy-api` / `epiphy-core` / `epiphy-fx3d` | CHANGED | V7 `$locals` 展开无节点预算、仅支持 `loadBatch`/`reloadAll` 无热更新、缺少原版数据包加载、顶层 `define.shaders` 零消费 | 增加 `$locals` 节点预算、`upsertBatch`/`upsertV7Program` 幂等热更新、原版 `data/<ns>/epiphy_v7/*.json` 加载器，并打通 `define.materials`/`define.shaders` 与统一 `lifeMode` | 防御指数展开 DoS 并补齐数据包/脚本热重载与着色器定义链路 | VERIFIED |
| MIG-EOM-002 | `epiphy-object-model` / `epiphy-core` | CHANGED | 跨目标同名 `unitId` 可复活已撤销槽位、外部 Map 可传 `isHostBaseline=true`、Stage B 排序与重定向缺运行期查询载体 | 强制全局 `unitId` 唯一、不可信输入强制 `isHostBaseline=false` 校验，并补齐 `EomFastGate` 排序/重定向/线程局部共享态运行期载体 | 防止门禁槽复活与主权伪造并补齐 Stage B 运行期接口 | VERIFIED |
| MIG-AUD-002 | `epiphy-audio` / `epiphy-core` | CHANGED | OGG 一次性原生堆解压、未监听 `SoundEngineLoadEvent`、外置音频跳过淡出、客户端缓存无配额与单报价可无限重放 | 改为流式带上限 OGG 解码与多声道混音、接入 `SoundEngineLoadEvent` 清理句柄、修复外置淡出与跨维预解码，并增加单报价配额、全服发片上限与 256 MB 客户端 LRU 缓存 | 消除资源重载悬空句柄、压缩炸弹与带宽放大隐患 | VERIFIED |
| MIG-GUI-007 | `epiphy-surface2d` / `epiphy-fx3d` / `epiphy-audio` | CHANGED | 面板默认快捷键为 `Num Lock`、`GLOBAL_GRAPH` 隐藏恢复按钮缺失、`fx3d`/`audio` 维护双份配置草稿、`surface2d` 硬编码 `"mxmod:"`/`"mxtgt:"` 前缀 | 默认快捷键调整为 `F8`、全视图恢复隐藏与搜索快捷键补齐、`fx3d`/`audio` 收敛至 `EpiphyPanelHostBridge` 单一事实源并清除跨模块私有前缀耦合 | 兼容无小键盘配列、修复交互回归并满足工程宪章 §7.1/§7.2 约束 | VERIFIED |
