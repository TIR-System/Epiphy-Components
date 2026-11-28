// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import net.minecraft.ChatFormatting
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Epiphy 模块化统一可视化配置界面（从 Forge 模组列表点击 Core 或任意已安装子模块的「配置 / Config」进入）。
 *
 * 工作机制：
 * - 打开时按序枚举 [EpiphyConfigSectionRegistry] 中已安装模块注册的 [EpiphyConfigSectionContributor]；
 * - 若传入 [focusSectionId]（例如从子模块的模组列表配置按钮打开），初始化完成后自动将视口滚动至对应分区标题处；
 * - 所有配置均保存于 `<gameDir>/config/epiphy-*.toml`，独立于世界存档目录。
 *
 * 已知边界：
 * - 界面草稿状态与当前打开的 `EpiphyConfigScreen` 会话绑定，点击取消或按 ESC 关闭界面时丢弃未保存的草稿变更。
 */
class EpiphyConfigScreen @JvmOverloads constructor(
    private val parent: Screen?,
    private val focusSectionId: String? = null
) : Screen(Component.translatable("epiphy.config.title")) {

    private sealed interface ListRow {
        val height: Int
    }

    private class CategoryRow(val sectionId: String, val title: Component) : ListRow {
        override val height: Int = 24
    }

    private class OptionRow(
        val label: Component,
        val tooltip: Component,
        val widget: AbstractWidget
    ) : ListRow {
        override val height: Int = 24
    }

    private var activeContributors: List<EpiphyConfigSectionContributor> = emptyList()
    private val rows = ArrayList<ListRow>(24)
    private var scrollOffset: Double = 0.0
    private var appliedInitialFocus: Boolean = false
    private var contentHeight: Int = 0
    private var activeDraggingWidget: AbstractWidget? = null

    private val headerHeight = 38
    private val footerHeight = 34
    private val controlWidth = 132

    override fun init() {
        super.init()
        if (activeContributors.isEmpty()) {
            activeContributors = EpiphyConfigSectionRegistry.snapshotSorted()
            for (c in activeContributors) {
                runCatching { c.loadDrafts() }
            }
        }
        rebuildRows()

        if (!appliedInitialFocus && !focusSectionId.isNullOrBlank()) {
            appliedInitialFocus = true
            scrollToSection(focusSectionId)
        }

        val btnY = this.height - 27
        val btnW = 104
        val gap = 8
        val totalW = btnW * 3 + gap * 2
        val startX = (this.width - totalW) / 2

        addRenderableWidget(
            Button.builder(Component.translatable("epiphy.config.button.reset")) {
                for (c in activeContributors) {
                    runCatching { c.resetDraftsToDefault() }
                }
                rebuildRows()
            }.bounds(startX, btnY, btnW, 20).build()
        )

        addRenderableWidget(
            Button.builder(Component.translatable("epiphy.config.button.cancel")) {
                onClose()
            }.bounds(startX + btnW + gap, btnY, btnW, 20).build()
        )

        addRenderableWidget(
            Button.builder(
                Component.translatable("epiphy.config.button.save").withStyle(ChatFormatting.AQUA)
            ) {
                for (c in activeContributors) {
                    runCatching { c.commitAndSave() }
                }
                onClose()
            }.bounds(startX + (btnW + gap) * 2, btnY, btnW, 20).build()
        )
    }

    private fun rebuildRows() {
        rows.clear()
        for (contributor in activeContributors) {
            rows.add(CategoryRow(contributor.sectionId, Component.translatable(contributor.categoryTitleKey)))
            val builder = EpiphyConfigSectionBuilder(controlWidth)
            runCatching { contributor.buildOptions(builder) }
            for (opt in builder.entries) {
                rows.add(OptionRow(opt.label, opt.tooltip, opt.widget))
            }
        }
        contentHeight = rows.sumOf { it.height } + 12
        clampScroll()
    }

    private fun scrollToSection(targetId: String) {
        var accY = 0
        for (row in rows) {
            if (row is CategoryRow && row.sectionId.equals(targetId, ignoreCase = true)) {
                scrollOffset = accY.toDouble()
                clampScroll()
                return
            }
            accY += row.height
        }
    }

    private fun viewportTop(): Int = headerHeight
    private fun viewportBottom(): Int = this.height - footerHeight
    private fun maxScroll(): Double = max(0, contentHeight - (viewportBottom() - viewportTop())).toDouble()

    private fun clampScroll() {
        scrollOffset = scrollOffset.coerceIn(0.0, maxScroll())
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        renderBackground(guiGraphics)

        val vTop = viewportTop()
        val vBottom = viewportBottom()
        val rowWidth = minOf(360, this.width - 28)
        val rowLeft = (this.width - rowWidth) / 2
        val inViewport = mouseY in vTop until vBottom

        guiGraphics.fill(0, vTop, this.width, vBottom, 0x68080C12)

        var hoveredTooltip: Component? = null
        guiGraphics.enableScissor(0, vTop, this.width, vBottom)
        try {
            var curY = vTop + 6 - scrollOffset.roundToInt()
            var optIndex = 0
            for (row in rows) {
                val rBottom = curY + row.height
                if (rBottom >= vTop && curY <= vBottom) {
                    when (row) {
                        is CategoryRow -> {
                            guiGraphics.fill(rowLeft, curY + 4, rowLeft + rowWidth, curY + row.height - 2, 0x70162436)
                            guiGraphics.fill(rowLeft, curY + 4, rowLeft + 3, curY + row.height - 2, 0xFF4FD2FF.toInt())
                            guiGraphics.drawString(
                                this.font,
                                row.title,
                                rowLeft + 8,
                                curY + 8,
                                0x7CEBFF,
                                true
                            )
                        }
                        is OptionRow -> {
                            val isHoverRow = inViewport && mouseX in rowLeft..(rowLeft + rowWidth) && mouseY in curY until rBottom
                            val bgCol = if (isHoverRow) {
                                0x552A3B52
                            } else if ((optIndex and 1) == 0) {
                                0x2E121822
                            } else {
                                0x18121822
                            }
                            guiGraphics.fill(rowLeft, curY + 1, rowLeft + rowWidth, rBottom - 1, bgCol)
                            guiGraphics.drawString(
                                this.font,
                                row.label,
                                rowLeft + 8,
                                curY + 8,
                                if (isHoverRow) 0xFFFFFF else 0xDCE4EE,
                                false
                            )
                            row.widget.x = rowLeft + rowWidth - controlWidth - 4
                            row.widget.y = curY + 2
                            row.widget.render(guiGraphics, if (inViewport) mouseX else -1000, if (inViewport) mouseY else -1000, partialTick)
                            if (isHoverRow) {
                                hoveredTooltip = row.tooltip
                            }
                            optIndex++
                        }
                    }
                } else if (row is OptionRow) {
                    row.widget.y = -1000
                    optIndex++
                }
                curY += row.height
            }
        } finally {
            guiGraphics.disableScissor()
        }

        val maxScr = maxScroll()
        if (maxScr > 0.5) {
            val viewH = (vBottom - vTop).coerceAtLeast(16)
            val barH = ((viewH * viewH).toDouble() / contentHeight.coerceAtLeast(1)).roundToInt().coerceIn(20, viewH - 4)
            val barY = vTop + ((scrollOffset / maxScr) * (viewH - barH)).roundToInt()
            val barX = rowLeft + rowWidth + 5
            guiGraphics.fill(barX, vTop + 2, barX + 3, vBottom - 2, 0x44000000)
            guiGraphics.fill(barX, barY, barX + 3, barY + barH, 0xAA66CCEE.toInt())
        }

        guiGraphics.fill(0, 0, this.width, vTop, 0xB80A0E16.toInt())
        guiGraphics.fill(0, vTop - 1, this.width, vTop, 0x884FD2FF.toInt())
        guiGraphics.fill(0, vBottom, this.width, this.height, 0xB80A0E16.toInt())
        guiGraphics.fill(0, vBottom, this.width, vBottom + 1, 0x664FD2FF)

        guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, 9, 0xFFFFFF)
        guiGraphics.drawCenteredString(
            this.font,
            Component.translatable("epiphy.config.subtitle"),
            this.width / 2,
            22,
            0x9AAABB
        )

        super.render(guiGraphics, mouseX, mouseY, partialTick)

        if (hoveredTooltip != null) {
            guiGraphics.renderTooltip(this.font, this.font.split(hoveredTooltip, 230), mouseX, mouseY)
        }
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        if (mouseY >= viewportTop() && mouseY < viewportBottom()) {
            scrollOffset -= delta * 18.0
            clampScroll()
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, delta)
    }

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (mouseY >= viewportTop() && mouseY < viewportBottom()) {
            for (row in rows) {
                if (row is OptionRow && row.widget.mouseClicked(mouseX, mouseY, button)) {
                    activeDraggingWidget = row.widget
                    return true
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        val dragging = activeDraggingWidget
        if (dragging != null && dragging.mouseDragged(mouseX, mouseY, button, dragX, dragY)) {
            return true
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val dragging = activeDraggingWidget
        activeDraggingWidget = null
        if (dragging != null && dragging.mouseReleased(mouseX, mouseY, button)) {
            return true
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun onClose() {
        this.minecraft?.setScreen(parent)
    }
}
