// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelSectionContributor
import dev.epiphy.core.i18n.BusMessages
import net.minecraft.ChatFormatting
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import java.util.Locale

/**
 * 将 `:epiphy-api` 的单一事实源 [PanelSectionContributor] 无损桥接为 `epiphy-core` 基础兜底配置页 [EpiphyConfigSectionContributor]，
 * 并维护可选的高级控制面板宿主界面工厂钩子。
 *
 * 设计目的与已知边界：
 * - 各模块只需编写一份 [PanelSectionContributor] 注册至 `ControlPanelRegistry` 并经本桥接器同步登记至 [EpiphyConfigSectionRegistry]，
 *   消除两套平行草稿与保存逻辑；
 * - 当运行环境安装了 `epiphy-surface2d` 时，由其注入 [preferredPanelScreenFactory]，使模组列表「配置」按钮直接进入工业几何控制面板；
 *   未安装 `epiphy-surface2d` 时自动回退至基础 [EpiphyConfigScreen]。
 */
object EpiphyPanelHostBridge {

    @Volatile
    var preferredPanelScreenFactory: ((parent: Screen?, focusSectionId: String?) -> Screen)? = null

    @Volatile
    var preferredStudioScreenFactory: ((parent: Screen?, initialTargetId: String?) -> Screen)? = null

    fun createBestConfigScreen(parent: Screen?, focusSectionId: String? = null): Screen {
        val factory = preferredPanelScreenFactory
        if (factory != null) {
            val created = runCatching { factory(parent, focusSectionId) }.getOrNull()
            if (created != null) return created
        }
        return EpiphyConfigScreen(parent, focusSectionId)
    }

    fun createStudioScreenOrNull(parent: Screen?, initialTargetId: String? = null): Screen? {
        val factory = preferredStudioScreenFactory ?: return null
        return runCatching { factory(parent, initialTargetId) }.getOrNull()
    }

    fun adaptToLegacySection(contributor: PanelSectionContributor): EpiphyConfigSectionContributor =
        object : EpiphyConfigSectionContributor {
            override val sectionId: String = contributor.sectionId
            override val sortOrder: Int = contributor.sortOrder
            override val categoryTitleKey: String = contributor.titleKey

            override fun loadDrafts() = contributor.loadDrafts()

            override fun resetDraftsToDefault() = contributor.resetDraftsToDefault()

            override fun commitAndSave() = contributor.commitAndSave()

            override fun buildOptions(builder: EpiphyConfigSectionBuilder) {
                for (item in contributor.buildControls()) {
                    when (item) {
                        is PanelControlItem.Toggle -> {
                            builder.addBoolean(item.labelKey, item.getter, item.setter)
                        }
                        is PanelControlItem.Choice -> {
                            val opts = item.options
                            builder.addCycle(
                                translationKey = item.labelKey,
                                getter = { item.getter() },
                                nextValue = { cur ->
                                    val idx = opts.indexOfFirst { it.optionId.equals(cur, ignoreCase = true) }
                                    opts[(if (idx < 0) 0 else idx + 1) % opts.size].optionId
                                },
                                formatter = { cur ->
                                    val opt = opts.firstOrNull { it.optionId.equals(cur, ignoreCase = true) } ?: opts.first()
                                    BusMessages.ui(opt.labelKey).withStyle(mapToneToChatColor(opt.tone))
                                },
                                setter = item.setter
                            )
                        }
                        is PanelControlItem.RangeNumber -> {
                            val fmtPattern = "%.${item.decimals.coerceIn(0, 4)}f"
                            builder.addRangeSlider(
                                translationKey = item.labelKey,
                                minVal = item.min,
                                maxVal = item.max,
                                step = item.step,
                                initial = item.getter(),
                                formatter = { v ->
                                    val numText = String.format(Locale.ROOT, fmtPattern, v)
                                    if (item.unitSuffix.isEmpty()) numText else "$numText ${item.unitSuffix}"
                                },
                                onChange = item.setter
                            )
                        }
                        is PanelControlItem.ActionTrigger -> {
                            val baseColor = if (item.dangerous) ChatFormatting.RED else ChatFormatting.AQUA
                            builder.addActionButton(
                                translationKey = item.labelKey,
                                buttonLabel = BusMessages.ui(item.buttonLabelKey).withStyle(baseColor)
                            ) { btn ->
                                val fb = runCatching { item.onInvoke() }.getOrElse {
                                    dev.epiphy.api.panel.PanelActionFeedback(false, "epiphy.config.button.exportFailed")
                                }
                                btn.message = BusMessages.ui(fb.messageKey, *fb.args.toTypedArray())
                                    .withStyle(if (fb.ok) ChatFormatting.GREEN else ChatFormatting.RED)
                            }
                        }
                        is PanelControlItem.StatBadge -> {
                            // 基础兜底页以只读提示按钮展示实时指标
                            builder.addActionButton(
                                translationKey = item.labelKey,
                                buttonLabel = Component.literal(item.valueSupplier()).withStyle(mapToneToChatColor(item.tone))
                            ) { btn ->
                                btn.message = Component.literal(item.valueSupplier()).withStyle(mapToneToChatColor(item.tone))
                            }
                        }
                    }
                }
            }

            private fun mapToneToChatColor(tone: PanelMetricTone): ChatFormatting = when (tone) {
                PanelMetricTone.NEUTRAL -> ChatFormatting.GRAY
                PanelMetricTone.ACCENT_CYAN -> ChatFormatting.AQUA
                PanelMetricTone.HEALTHY_MINT -> ChatFormatting.GREEN
                PanelMetricTone.WARNING_AMBER -> ChatFormatting.GOLD
                PanelMetricTone.FAULT_CRIMSON -> ChatFormatting.RED
            }
        }
}
