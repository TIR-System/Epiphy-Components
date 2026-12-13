// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.panel

/**
 * 跨模块横向控制面板与通用 GUI 基座纯数据契约（宿主、渲染 API 与脚本引擎无关）。
 *
 * 设计契约与已知边界：
 * - `epiphy-surface2d` 中的 GUI 面板仅作为通用渲染与交互基座，不硬编码任何具体模块（如 `Core`、`EOM`、`Bus`、`FX3D`、`Audio`）的业务内容；
 * - 各模块在自身内部实现本包定义的贡献器接口并向 [ControlPanelRegistry] 注册（可选依赖连接）；未安装的模块自然缺省，不产生悬空耦合；
 * - 已知边界：本契约层仅承载结构化状态、纯数据拓扑图节点/边模型与动作回调，不包含游戏渲染类或像素绘制闭包；
 *   处于 `FAULT_QUARANTINED` 故障隔离态时，宿主基座强制屏蔽所有写回调并以只读态展示。
 */
enum class PanelExecutionDomain {
    /** 客户端本机立即生效的配置或本地预览动作。 */
    CLIENT_LOCAL,

    /** 需经服务端真实权限阀核验后方可落地的受控治理动作。 */
    SERVER_GOVERNED
}

/**
 * 贡献项对底座运行模式的前置要求。
 */
enum class PanelModeRequirement {
    /** 在 `GOVERNED_CORE_BUS` 与 `PASSTHROUGH_CORE_LITE` 下均展示。 */
    ANY,

    /** 仅在 `GOVERNED_CORE_BUS` 受控总线在场时展示（`core-lite` 下自动隐藏）。 */
    REQUIRE_GOVERNED_BUS
}

/**
 * 控制面板顶层工作区分类。
 */
enum class PanelWorkspaceTab {
    /** 系统总览与快捷导航。 */
    OVERVIEW_GUIDE,

    /** 已接入模块功能开关与参数控制。 */
    MODULE_CONTROLS,

    /** 跨模块注入点与织入共存拓扑可视化。 */
    EOM_TOPOLOGY,

    /** 性能遥测、健康自检与模块实时预览工作台。 */
    DEBUG_WORKBENCH
}

/**
 * 语义色调（由宿主 `PanelTheme` 映射为具体视觉令牌，此处不携带任何 RGB 魔法数）。
 */
enum class PanelMetricTone {
    NEUTRAL,
    ACCENT_CYAN,
    HEALTHY_MINT,
    WARNING_AMBER,
    FAULT_CRIMSON
}

/**
 * 动作按钮触发后的结构化双语反馈。
 */
data class PanelActionFeedback(
    val ok: Boolean,
    val messageKey: String,
    val args: List<Any> = emptyList()
)

/**
 * 分步引导或概览快捷跳转条目描述符。
 */
data class PanelOnboardingStep(
    val stepId: String,
    val indexCode: String,
    val titleKey: String,
    val summaryKey: String,
    val detailKey: String,
    val targetTab: PanelWorkspaceTab,
    val targetSectionId: String? = null
)

/**
 * 各模块向概览页顶部数字仪表栏贡献的关键读数项。
 */
data class PanelOverviewStat(
    val statId: String,
    val moduleId: String,
    val sortOrder: Int,
    val labelKey: String,
    val valueSupplier: () -> String,
    val highlightWarnPredicate: () -> Boolean = { false }
)

/**
 * 各模块向概览页「已接入模块域」清单贡献的状态行。
 */
data class PanelDomainStatus(
    val domainId: String,
    val moduleId: String,
    val sortOrder: Int,
    val titleKey: String,
    val statusSupplier: () -> PanelActionFeedback
)

/**
 * 枚举循环选项。
 */
data class PanelChoiceOption(
    val optionId: String,
    val labelKey: String,
    val tone: PanelMetricTone = PanelMetricTone.NEUTRAL
)

/**
 * 单个控制面板交互项的强类型密封层次。
 */
sealed interface PanelControlItem {
    val id: String
    val labelKey: String
    val tooltipKey: String
    val domain: PanelExecutionDomain

    data class Toggle(
        override val id: String,
        override val labelKey: String,
        override val tooltipKey: String = "$labelKey.tooltip",
        override val domain: PanelExecutionDomain = PanelExecutionDomain.CLIENT_LOCAL,
        val defaultValue: Boolean = false,
        val getter: () -> Boolean,
        val setter: (Boolean) -> Unit
    ) : PanelControlItem

    data class Choice(
        override val id: String,
        override val labelKey: String,
        override val tooltipKey: String = "$labelKey.tooltip",
        override val domain: PanelExecutionDomain = PanelExecutionDomain.CLIENT_LOCAL,
        val options: List<PanelChoiceOption>,
        val defaultOptionId: String,
        val getter: () -> String,
        val setter: (String) -> Unit
    ) : PanelControlItem {
        init {
            require(options.isNotEmpty()) { "Choice control '$id' must declare at least one option" }
        }
    }

    data class RangeNumber(
        override val id: String,
        override val labelKey: String,
        override val tooltipKey: String = "$labelKey.tooltip",
        override val domain: PanelExecutionDomain = PanelExecutionDomain.CLIENT_LOCAL,
        val min: Double,
        val max: Double,
        val step: Double,
        val defaultValue: Double,
        val unitSuffix: String = "",
        val decimals: Int = 2,
        val getter: () -> Double,
        val setter: (Double) -> Unit
    ) : PanelControlItem {
        init {
            require(min.isFinite() && max.isFinite() && max >= min) { "Invalid range [$min, $max] for '$id'" }
            require(step.isFinite() && step > 0.0) { "Step must be > 0 for '$id'" }
        }
    }

    data class ActionTrigger(
        override val id: String,
        override val labelKey: String,
        override val tooltipKey: String = "$labelKey.tooltip",
        val buttonLabelKey: String,
        override val domain: PanelExecutionDomain = PanelExecutionDomain.CLIENT_LOCAL,
        val dangerous: Boolean = false,
        val confirmPromptSupplier: (() -> PanelActionFeedback)? = null,
        val onInvoke: () -> PanelActionFeedback
    ) : PanelControlItem

    data class StatBadge(
        override val id: String,
        override val labelKey: String,
        override val tooltipKey: String = "$labelKey.tooltip",
        override val domain: PanelExecutionDomain = PanelExecutionDomain.CLIENT_LOCAL,
        val tone: PanelMetricTone = PanelMetricTone.NEUTRAL,
        val valueSupplier: () -> String
    ) : PanelControlItem
}

/**
 * 单个模块向控制面板横向贡献的配置分区契约。
 */
interface PanelSectionContributor {
    val sectionId: String
    val moduleId: String
    val indexBadge: String
    val sortOrder: Int
    val titleKey: String
    val subtitleKey: String
    val modeRequirement: PanelModeRequirement
        get() = PanelModeRequirement.ANY

    fun loadDrafts()
    fun resetDraftsToDefault()
    fun buildControls(): List<PanelControlItem>
    fun commitAndSave()
}

// =============================================================================
// 通用节点连线拓扑视图契约（供 EOM 注入链、Mixin 宿主共存图、来源 Mod 足迹与四维枢轴跳转复用）
// =============================================================================

/**
 * 拓扑工作区支持的一级视图形态（清单列表、整体结构全景、单点聚焦链、来源 Mod 改动足迹）。
 */
enum class PanelTopologyViewMode {
    /** 全宽清单表格：按目标点/模块/状态检索并支持行内门禁快捷开关与直达单链。 */
    LIST_LEDGER,

    /** 整体结构全景画布：跨模块、跨目标类与共享槽位的宏观连线图（支持平移缩放与下钻）。 */
    GLOBAL_GRAPH,

    /** 单点聚焦链画布：以单个宿主目标点为中心的完整多列原理图与底部检视器。 */
    FOCUSED_CHAIN,

    /** 来源 Mod 改动足迹视图：集中呈现单个 Mod（含未走 EOM 的外部 Mixin）修改的全部宿主目标类与配置。 */
    MOD_FOOTPRINT
}

/**
 * 四维实体枢轴跳转描述符（支持在 Mod、宿主目标类、织入节点与共享门禁槽之间一键交叉定位）。
 */
data class PanelTopologyPivotLink(
    /** 目标提供器 ID；为 `null` 时保持在当前提供器内部跳转。 */
    val targetProviderId: String? = null,
    val targetViewMode: PanelTopologyViewMode,
    val targetEntityId: String,
    val labelKey: String,
    val labelArgs: List<Any> = emptyList()
)

data class PanelTopologyTargetEntry(
    val targetId: String,
    /** 若非空则优先按该本地化键翻译目标主标题，否则回退显示 [fallbackTitle]。 */
    val titleKey: String? = null,
    val fallbackTitle: String,
    val subtitle: String,
    val badgeText: String = "",
    val statusTone: PanelMetricTone = PanelMetricTone.HEALTHY_MINT,
    val searchKeywords: List<String> = emptyList(),
    /** 可选来源模组 ID（用于在清单视图中标注归属并一键跳转至 Mod 足迹视图）。 */
    val ownerModId: String = "",
    /** 可选来源模组可读显示名或 `.jar` 归属摘要。 */
    val ownerModLabel: String = "",
    /** 可选门禁槽或共存摘要短文本（如 `Slot #2 · Active` 或 `Epiphy 1 · Ext 2`）。 */
    val slotSummary: String = "",
    /** 可选清单行内快捷开关（故障隔离只读态下应为 `null`）。 */
    val quickToggle: PanelTopologyToggleControl? = null
)

data class PanelTopologyNode(
    val nodeId: String,
    val columnIndex: Int,
    val rowOrder: Int = 0,
    val headerKey: String? = null,
    val headerArgs: List<Any> = emptyList(),
    val primaryText: String,
    val primaryIsKey: Boolean = false,
    val primaryArgs: List<Any> = emptyList(),
    val secondaryText: String,
    val secondaryIsKey: Boolean = false,
    val secondaryArgs: List<Any> = emptyList(),
    val tone: PanelMetricTone = PanelMetricTone.NEUTRAL,
    val selectable: Boolean = false,
    val selected: Boolean = false,
    val rawTooltip: String? = null,
    val directClickAction: (() -> PanelActionFeedback?)? = null,
    /** 选中该节点后底部检视器可呈现的交叉枢轴跳转动作列表。 */
    val pivotLinks: List<PanelTopologyPivotLink> = emptyList(),
    /** 双击该节点时优先触发的一键下钻/枢轴跳转目标。 */
    val doubleClickPivot: PanelTopologyPivotLink? = null
)

data class PanelTopologyEdge(
    val fromNodeId: String,
    val toNodeId: String,
    val tone: PanelMetricTone = PanelMetricTone.NEUTRAL,
    val dashed: Boolean = false,
    val animatedFlow: Boolean = false,
    val verticalChain: Boolean = false
)

data class PanelTopologyToggleControl(
    val controlId: String,
    val labelKey: String,
    val active: Boolean,
    val onToggle: () -> PanelActionFeedback
)

data class PanelTopologyActionControl(
    val actionId: String,
    val labelKey: String,
    val tooltipKey: String? = null,
    val dangerous: Boolean = false,
    val confirmPromptSupplier: (() -> PanelActionFeedback)? = null,
    val onInvoke: () -> PanelActionFeedback
)

/**
 * 底部检视器可展开/可滚动列表的结构化单行条目（用于呈现方法级 Mixin 注入点、`@At` 织入位以及同一宿主方法上的 EOM 节点并列对照）。
 */
data class PanelTopologyDetailRow(
    val badgeText: String,
    val primaryText: String,
    val secondaryText: String = "",
    val tone: PanelMetricTone = PanelMetricTone.NEUTRAL,
    val copyPayload: String = "",
    val badgeKey: String? = null,
    val badgeArgs: List<Any> = emptyList(),
    val secondaryKey: String? = null,
    val secondaryArgs: List<Any> = emptyList(),
    val highlighted: Boolean = false
)

/**
 * 供跨模块解耦查询某 Mixin 类上已挂载的 EOM 受管方法节点只读快照（零 `:epiphy-object-model` 编译期耦合）。
 */
data class PanelManagedHookEntry(
    val unitId: String,
    val owner: String,
    val targetPoint: String,
    val sourceMethodName: String,
    val sourceMethodDescriptor: String,
    val injectorKind: String,
    val slotId: Int,
    val slotActive: Boolean,
    val faultCount: Int,
    val faultThreshold: Int
)

data class PanelTopologyGraphView(
    val canvasHeaderKey: String,
    val totalColumns: Int,
    val nodes: List<PanelTopologyNode>,
    val edges: List<PanelTopologyEdge>,
    val inspectorPrimaryKey: String? = null,
    val inspectorPrimaryArgs: List<Any> = emptyList(),
    val inspectorPrimaryRaw: String = "",
    val inspectorSecondaryRaw: String = "",
    val inspectorToggle: PanelTopologyToggleControl? = null,
    val inspectorAction: PanelTopologyActionControl? = null,
    /** 底部检视器右侧可一键点击的交叉枢轴跳转按钮集合（如「查看此 Mod 全部改动」「穿透外部 Mixin 共存」）。 */
    val inspectorPivots: List<PanelTopologyPivotLink> = emptyList(),
    /** 是否在画布上启用交互式平移与缩放相机。 */
    val interactiveCamera: Boolean = false,
    /** 结构化注入点明细行。 */
    val inspectorDetailRows: List<PanelTopologyDetailRow> = emptyList()
)

/**
 * 模块可插拔拓扑图数据源契约（例如由 `epiphy-core` 贡献 EOM 受管注入链，由 `epiphy-bus` 贡献 Mixin 宿主共存与 Mod 归源图）。
 */
interface PanelTopologyContributor {
    val providerId: String
    val moduleId: String
    val sortOrder: Int
    val tabLabelKey: String
    val modeRequirement: PanelModeRequirement
        get() = PanelModeRequirement.ANY

    /** 刷新底层快照缓存。 */
    fun refreshSnapshot()

    /** 快照单调版本号（用于异步快照采集完成后自动使 UI 缓存失效并重绘）。 */
    fun snapshotVersion(): Int = 0

    /** 返回清单列表与目标导航条目（可按需附带来源模组与行内开关）。 */
    fun listTargets(writeLocked: Boolean): List<PanelTopologyTargetEntry> = listTargets()

    /** 返回目标项列表（无参兼容重载）。 */
    fun listTargets(): List<PanelTopologyTargetEntry>

    /** 构建指定目标与当前选中节点的单点聚焦链纯数据视图。 */
    fun buildGraphView(targetId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView?

    /** 可选：构建跨模块、跨目标点的整体结构全景视图（支持平移缩放与下钻单链）。 */
    fun buildGlobalGraphView(selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? = null

    /** 可选：构建以指定来源 Mod (`modId`) 为中心的改动足迹视图（列出该 Mod 的全部目标类/节点/共存关系）。 */
    fun buildModFootprintView(modId: String, selectedNodeId: String?, writeLocked: Boolean): PanelTopologyGraphView? = null

    /** 可选顶栏附加工具按钮（如导出 JSON 快照）。 */
    fun toolbarActions(): List<PanelTopologyActionControl> = emptyList()

    /** 是否支持剪贴板快照导出（用于决定是否展示复制按钮，避免渲染帧每帧序列化）。 */
    val supportsClipboardExport: Boolean
        get() = false

    /** 可选剪贴板文本导出（仅在点击复制按钮时按需调用）。 */
    fun exportClipboardText(): String? = null
}

// =============================================================================
// 通用诊断遥测与健康自检贡献契约（供 Core / Bus / 各子系统向 GUI 基座写入监控数据）
// =============================================================================

data class PanelLatencyRow(
    val id: String,
    val label: String,
    val totalSamples: Long,
    val avgMs: Double,
    val p95Ms: Double,
    val maxMs: Double
)

data class PanelHealthRow(
    val id: String,
    val groupId: String,
    val checkName: String,
    val passed: Boolean,
    val detail: String
)

interface PanelDiagnosticsContributor {
    val contributorId: String
    val moduleId: String
    val sortOrder: Int

    fun captureLatencyRows(): List<PanelLatencyRow> = emptyList()
    fun captureHealthRows(): List<PanelHealthRow> = emptyList()
    fun refreshHealthChecks() {}
    fun resetCircuitBreakers() {}
}

// =============================================================================
// Stage S3.5-C / S4 跨模块声明式能力编排与多格式导出契约（零硬编码扩展）
// =============================================================================

/**
 * 2D 画布几何变换纯数据模型（用于 `StudioParamSpec.Transform2D` 与 2D 拖拽画布双向同步）。
 */
data class StudioTransform2D(
    val x: Double = 0.5,
    val y: Double = 0.5,
    val anchor: String = "center",
    val scale: Double = 1.0,
    val angle: Double = 0.0
)

/**
 * Studio 预设选择器条目，附带通俗易懂的用途摘要键或原文，方便创作者直观挑选。
 */
data class StudioPresetOption(
    val presetId: String,
    val labelKey: String = "",
    val summaryKey: String = "",
    val rawLabel: String = "",
    val rawSummary: String = ""
)

/**
 * Studio 实时预览区支持的渲染与听觉预览特征枚举（纯数据描述符，零 MC/GL 依赖）。
 */
enum class StudioPreviewCapability {
    CANVAS_2D_GIZMO,
    WORLD_LIVE_PREVIEW,
    MINI_3D_VIEWPORT,
    AUDIO_AUDITION,
    CURVE_PLOT
}

/**
 * Studio 三源媒体浏览器单条只读共享资产条目（原版/Mod、本地 `file:`、服务端 `server:`）。
 */
data class StudioMediaAssetEntry(
    val id: String,
    val sourceKind: String,
    val displayName: String,
    val detail: String = "",
    val sizeBytes: Long = -1L,
    val cachedLocally: Boolean = false
)

/**
 * 媒体模块向纯 GUI 宿主注册的无耦合只读资产列举与本地试听服务提供接口（SPI）。
 *
 * 职责边界与已知边界：
 * - 由功能模块客户端在启动时向 [ControlPanelRegistry] 注册实现；`epiphy-surface2d` 仅消费本纯 JVM 接口，不反向引用同级功能模块任何类；
 * - 若未安装对应扩展模块，浏览器仍可扫描原版资源并执行基础试听，仅隐藏 `file:` / `server:` 扩展操作。
 */
interface StudioMediaHostSpi {
    fun listLocalAudioFiles(): List<StudioMediaAssetEntry>
    fun listLocalAudioAliases(): Map<String, String>
    fun upsertLocalAudioAlias(aliasId: String, fileRef: String): Boolean
    fun deleteLocalAudioAlias(aliasId: String): Boolean
    fun openLocalAudioDirectory(): Boolean
    fun listServerSharedAudio(): List<StudioMediaAssetEntry>
    fun requestRefreshServerSharedAudio()
    fun serverSharedCatalogVersion(): Long = 0L
    fun auditionSound(
        soundId: String,
        volume: Float = 1.0f,
        pitch: Float = 1.0f,
        range: Float = 24.0f,
        falloff: String = "smooth",
        spatial3D: Boolean = false
    ): Boolean
    fun stopAudition()
    fun activeAuditionSoundId(): String?
    fun modulateAudition(
        volume: Float = 1.0f,
        pitch: Float = 1.0f,
        range: Float = 24.0f,
        falloff: String = "smooth",
        spatial3D: Boolean = false
    ): Boolean = false
}

/**
 * 声明式能力参数规范：各功能模块在自身内部声明参数 Schema、物理量纲与默认值，由 GUI 基座动态渲染调参控件。
 */
sealed class StudioParamSpec {
    abstract val paramId: String
    abstract val labelKey: String
    open val groupId: String get() = "basic"
    open val tooltipKey: String? get() = null

    data class GroupHeader(
        override val paramId: String,
        override val labelKey: String,
        val defaultExpanded: Boolean = true,
        override val groupId: String = paramId
    ) : StudioParamSpec()

    data class Text(
        override val paramId: String,
        override val labelKey: String,
        val defaultValue: String,
        val maxLength: Int = 256,
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class Toggle(
        override val paramId: String,
        override val labelKey: String,
        val defaultValue: Boolean,
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class Choice(
        override val paramId: String,
        override val labelKey: String,
        val options: List<PanelChoiceOption>,
        val defaultOptionId: String,
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class Range(
        override val paramId: String,
        override val labelKey: String,
        val minValue: Double,
        val maxValue: Double,
        val step: Double,
        val unitSuffix: String = "",
        val defaultValue: Double,
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class Color(
        override val paramId: String,
        override val labelKey: String,
        val defaultHex: String = "#D65A31",
        val allowAlpha: Boolean = false,
        override val groupId: String = "appearance",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class BlockRef(
        override val paramId: String,
        override val labelKey: String,
        val defaultBlockId: String = "minecraft:stone",
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class ItemRef(
        override val paramId: String,
        override val labelKey: String,
        val defaultItemId: String = "minecraft:diamond_sword",
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class SoundRef(
        override val paramId: String,
        override val labelKey: String,
        val defaultSoundId: String = "minecraft:block.note_block.harp",
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class Transform2D(
        override val paramId: String,
        override val labelKey: String,
        val defaultTransform: StudioTransform2D = StudioTransform2D(),
        override val groupId: String = "layout",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()

    data class PresetRef(
        override val paramId: String,
        override val labelKey: String,
        val domainId: String,
        val defaultPresetId: String = "",
        val optionsSupplier: () -> List<StudioPresetOption> = { emptyList() },
        override val groupId: String = "basic",
        override val tooltipKey: String? = null
    ) : StudioParamSpec()
}

/**
 * 跨模块统一四格式导出包（标准 V7 JSON / 扁平命令 / KubeJS 调用片段 / 可复用 `define` 预设）。
 */
data class StudioExportBundle(
    val v7StepJson: String,
    val flatCommand: String,
    val kubeJsSnippet: String,
    val definePresetJson: String = ""
)

/**
 * Studio 文本导入解析结果：区分「不属于当前目标（继续尝试其他目标）」「合法命中并回填」与「明确命中当前目标但存在非法操作/参数越界（立即中止并报告原因）」。
 */
sealed interface StudioImportOutcome {
    data object Unmatched : StudioImportOutcome

    data class Accepted(
        val values: Map<String, Any>,
        val warningKey: String? = null,
        val warningArgs: List<Any> = emptyList()
    ) : StudioImportOutcome

    data class Rejected(
        val reasonKey: String,
        val reasonArgs: List<Any> = emptyList()
    ) : StudioImportOutcome
}

/**
 * 跨模块声明式能力导出描述符（Stage S3.5-C / S5 标准扩展点）。
 *
 * 职责边界与已知边界：
 * - 各模块（`epiphy-surface2d`、`epiphy-fx3d`、`epiphy-audio`、`epiphy-worldops`、`epiphy-core` 等）在自身内部注册本描述符，声明其原生能力参数与四格式导出逻辑；
 * - GUI 基座仅消费本纯数据接口动态生成参数表单、实时沙盒预览与双向导入/导出按钮，严禁反向引用任何功能模块内部类；
 * - 已知边界：本契约仅描述参数编排、本地沙盒预览与纯文本双向解析，不承载服务端广播权限审批（派发鉴权仍由服务端 `ControlBusSpi` 独立执行）。
 */
interface StudioTargetDescriptor {
    val targetId: String
    val moduleId: String
    val sortOrder: Int
    val titleKey: String
    val subtitleKey: String
    val v7OnTarget: String

    val previewCapabilities: Set<StudioPreviewCapability>
        get() = emptySet()

    fun buildParams(): List<StudioParamSpec>

    fun isParamVisible(spec: StudioParamSpec, values: Map<String, Any>): Boolean = true

    fun exportAll(values: Map<String, Any>): StudioExportBundle

    fun unsupportedExportReason(formatId: String, values: Map<String, Any>): Pair<String, List<Any>>? = null

    fun triggerPreview(values: Map<String, Any>): PanelActionFeedback =
        PanelActionFeedback(false, "epiphy_surface2d.studio.preview.unsupported")

    fun stopPreview() {}

    fun onParamMutated(paramId: String, newValue: Any, currentValues: Map<String, Any>): Map<String, Any> = emptyMap()

    fun importFromText(rawText: String): Map<String, Any>? = null

    fun parseImport(rawText: String): StudioImportOutcome {
        val legacy = importFromText(rawText)
        return if (legacy != null && legacy.isNotEmpty()) {
            StudioImportOutcome.Accepted(legacy)
        } else {
            StudioImportOutcome.Unmatched
        }
    }
}
