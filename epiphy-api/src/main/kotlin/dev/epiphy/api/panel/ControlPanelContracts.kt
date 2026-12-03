// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.api.panel

/**
 * 跨模块横向控制面板纯数据描述符与控件密封代数模型（宿主与渲染器无关）。
 *
 * 设计契约与已知边界：
 * - 各业务子模块仅面向本包注册纯声明元数据与回调，不引用任何游戏界面类或图形库符号；
 * - 已知边界：本契约层仅承载控件状态读写、动作意图触发与结构化指标，不包含自定义像素绘制闭包；
 *   处于 `FAULT_QUARANTINED` 故障隔离态时，宿主界面将忽略所有写回调并以只读态展示当前值。
 */
enum class PanelExecutionDomain {
    /** 客户端本机立即生效的配置或本地沙盒动作。 */
    CLIENT_LOCAL,

    /** 需经服务端真实权限阀核验后方可落地的受控治理动作。 */
    SERVER_GOVERNED
}

/**
 * 分区对底座运行模式的前置要求。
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
    /** 系统总览与分步新手引导。 */
    OVERVIEW_GUIDE,

    /** 已接入模块功能开关与参数控制。 */
    MODULE_CONTROLS,

    /** EOM 注入点、整数槽与阶段 A/B 拓扑可视化。 */
    EOM_TOPOLOGY,

    /** 五元组性能遥测、健康自检与 2D 动效预览调试窗。 */
    DEBUG_WORKBENCH
}

/**
 * 指标徽章语义色调（由宿主 `PanelTheme` 映射为具体色值，此处不携带任何 RGB 魔法数）。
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
 * 分步新手引导条目描述符。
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
 * 单个模块向控制面板横向贡献的功能分区契约。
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

    /** 打开界面时从底层配置加载草稿状态。 */
    fun loadDrafts()

    /** 将本分区草稿重置为默认值。 */
    fun resetDraftsToDefault()

    /** 构建本分区的强类型控制项列表。 */
    fun buildControls(): List<PanelControlItem>

    /** 提交保存草稿并即时同步运行期镜像字段。 */
    fun commitAndSave()
}
