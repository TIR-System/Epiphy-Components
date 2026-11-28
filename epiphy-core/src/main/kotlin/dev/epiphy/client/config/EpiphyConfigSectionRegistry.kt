// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import net.minecraft.ChatFormatting
import net.minecraft.client.gui.components.AbstractSliderButton
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * 游戏内配置中心的可插拔分区构建器与注册表。
 *
 * 设计目的：
 * - `epiphy-core` 仅维护配置界面容器与滚动交互，各独立模块（如 `epiphy_surface2d`、`epiphy_fx3d`、`epiphy_audio`）
 *   在客户端初始化时向 [EpiphyConfigSectionRegistry] 注册各自的配置分区；
 * - 未安装的模块不会在界面上留下无效开关，已安装的模块则可在各自的模组列表「配置」入口中直接打开并定位至对应分区。
 *
 * 已知边界：
 * - 仅限客户端线程在界面初始化与交互期间调用构建方法。
 */
class EpiphyConfigSectionBuilder internal constructor(val controlWidth: Int) {

    data class BuiltOptionEntry(
        val label: Component,
        val tooltip: Component,
        val widget: AbstractWidget
    )

    internal val entries = ArrayList<BuiltOptionEntry>(8)

    fun addBoolean(translationKey: String, getter: () -> Boolean, setter: (Boolean) -> Unit) {
        val btn = Button.builder(formatBoolLabel(getter())) { b ->
            val next = !getter()
            setter(next)
            b.message = formatBoolLabel(next)
        }.bounds(0, 0, controlWidth, 20).build()
        entries.add(
            BuiltOptionEntry(
                label = Component.translatable(translationKey),
                tooltip = Component.translatable("$translationKey.tooltip"),
                widget = btn
            )
        )
    }

    fun <E : Any> addCycle(
        translationKey: String,
        getter: () -> E,
        nextValue: (E) -> E,
        formatter: (E) -> Component,
        setter: (E) -> Unit
    ) {
        val btn = Button.builder(formatter(getter())) { b ->
            val next = nextValue(getter())
            setter(next)
            b.message = formatter(next)
        }.bounds(0, 0, controlWidth, 20).build()
        entries.add(
            BuiltOptionEntry(
                label = Component.translatable(translationKey),
                tooltip = Component.translatable("$translationKey.tooltip"),
                widget = btn
            )
        )
    }

    fun addRangeSlider(
        translationKey: String,
        minVal: Double,
        maxVal: Double,
        step: Double,
        initial: Double,
        formatter: (Double) -> String,
        onChange: (Double) -> Unit
    ) {
        val span = (maxVal - minVal).coerceAtLeast(1e-6)
        val norm0 = ((initial - minVal) / span).coerceIn(0.0, 1.0)
        val slider = object : AbstractSliderButton(0, 0, controlWidth, 20, CommonComponents.EMPTY, norm0) {
            private fun currentQuantized(): Double {
                val raw = minVal + this.value * span
                val snapped = (raw / step).roundToInt() * step
                return snapped.coerceIn(minVal, maxVal)
            }

            init {
                updateMessage()
            }

            override fun updateMessage() {
                this.message = Component.literal(formatter(currentQuantized())).withStyle(ChatFormatting.YELLOW)
            }

            override fun applyValue() {
                onChange(currentQuantized())
            }
        }
        entries.add(
            BuiltOptionEntry(
                label = Component.translatable(translationKey),
                tooltip = Component.translatable("$translationKey.tooltip"),
                widget = slider
            )
        )
    }

    fun addActionButton(
        translationKey: String,
        buttonLabel: Component,
        onPress: (Button) -> Unit
    ) {
        val btn = Button.builder(buttonLabel) { b -> onPress(b) }
            .bounds(0, 0, controlWidth, 20)
            .build()
        entries.add(
            BuiltOptionEntry(
                label = Component.translatable(translationKey),
                tooltip = Component.translatable("$translationKey.tooltip"),
                widget = btn
            )
        )
    }

    companion object {
        fun formatBoolLabel(v: Boolean): Component =
            if (v) {
                Component.translatable("epiphy.config.value.on").withStyle(ChatFormatting.GREEN)
            } else {
                Component.translatable("epiphy.config.value.off").withStyle(ChatFormatting.GRAY)
            }
    }
}

/**
 * 单个模块向统一配置界面贡献的分段契约。
 */
interface EpiphyConfigSectionContributor {
    val sectionId: String
    val sortOrder: Int
    val categoryTitleKey: String

    /** 打开界面时从当前模块配置读取草稿初始值。 */
    fun loadDrafts()

    /** 点击「恢复默认」时将草稿重置为模块默认值。 */
    fun resetDraftsToDefault()

    /** 向界面构建器追加本分区的配置控件。 */
    fun buildOptions(builder: EpiphyConfigSectionBuilder)

    /** 点击「保存」时将草稿写回模块的 `ForgeConfigSpec` 并立即热同步运行期镜像字段。 */
    fun commitAndSave()
}

object EpiphyConfigSectionRegistry {
    private val contributors = CopyOnWriteArrayList<EpiphyConfigSectionContributor>()

    fun register(contributor: EpiphyConfigSectionContributor) {
        contributors.removeIf { it.sectionId.equals(contributor.sectionId, ignoreCase = true) }
        contributors.add(contributor)
    }

    fun snapshotSorted(): List<EpiphyConfigSectionContributor> =
        contributors.sortedWith(compareBy<EpiphyConfigSectionContributor> { it.sortOrder }.thenBy { it.sectionId })
}
