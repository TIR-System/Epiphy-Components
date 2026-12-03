// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.client.config

import dev.epiphy.core.i18n.BusMessages
import net.minecraft.ChatFormatting
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.AbstractWidget
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Epiphy 模块化分层配置界面（主界面导航 Hub + 模块专属子界面）。
 *
 * 工作机制：
 * - 从 `Epiphy Core` 的模组列表【配置】进入时（`focusSectionId == null`），默认展示主界面导航卡片，列出所有已安装模块分区；
 * - 从任意独立功能模块（`Surface2D` / `3DFX` / `Audio`）的【配置】进入时，直接定位至该模块专属子界面，并支持通过顶部「← 主界面」切换至总览或其他模块；
 * - 所有配置分别落盘至 `<gameDir>/config/epiphy-*.toml` 与 `<gameDir>/config/epiphy_<module>-client.toml`，独立于世界存档目录。
 *
 * 已知边界：
 * - 界面草稿状态与当前打开的 `EpiphyConfigScreen` 会话绑定，点击取消或按 ESC 关闭界面时丢弃未保存的草稿变更。
 */
class EpiphyConfigScreen @JvmOverloads constructor(
    private val parent: Screen?,
    private val focusSectionId: String? = null
) : Screen(BusMessages.ui("epiphy.config.title")) {

    private sealed interface ListRow {
        val height: Int
    }

    private class HubCardRow(
        val contributor: EpiphyConfigSectionContributor,
        val title: Component,
        val optionCount: Int,
        val enterButton: Button
    ) : ListRow {
        override val height: Int = 34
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
    private var activeSectionId: String? = focusSectionId?.trim()?.takeIf { it.isNotEmpty() }
    private val rows = ArrayList<ListRow>(24)
    private var scrollOffset: Double = 0.0
    private var contentHeight: Int = 0
    private var activeDraggingWidget: AbstractWidget? = null

    private val headerHeight = 40
    private val footerHeight = 34
    private val controlWidth = 132

    private fun resolveActiveContributor(): EpiphyConfigSectionContributor? {
        val id = activeSectionId ?: return null
        return activeContributors.firstOrNull { it.sectionId.equals(id, ignoreCase = true) }
    }

    override fun init() {
        super.init()
        if (activeContributors.isEmpty()) {
            activeContributors = EpiphyConfigSectionRegistry.snapshotSorted()
            for (c in activeContributors) {
                runCatching { c.loadDrafts() }
            }
        }
        // 若传入的 focusSectionId 不在已安装模块列表中，回退至主界面
        if (activeSectionId != null && resolveActiveContributor() == null) {
            activeSectionId = null
        }

        rebuildNavigationAndChrome()
        rebuildRows()
    }

    private fun switchToSection(sectionId: String?) {
        activeSectionId = sectionId
        scrollOffset = 0.0
        clearWidgets()
        rebuildNavigationAndChrome()
        rebuildRows()
    }

    private fun rebuildNavigationAndChrome() {
        val currentSub = resolveActiveContributor()
        if (currentSub != null) {
            addRenderableWidget(
                Button.builder(BusMessages.ui("epiphy.config.button.backToHub")) {
                    switchToSection(null)
                }.bounds(10, 10, 76, 20).build()
            )
        }

        val btnY = this.height - 27
        val btnW = 104
        val gap = 8
        val totalW = btnW * 3 + gap * 2
        val startX = (this.width - totalW) / 2

        val resetLabel = if (currentSub != null) {
            BusMessages.ui("epiphy.config.button.resetPage")
        } else {
            BusMessages.ui("epiphy.config.button.reset")
        }
        addRenderableWidget(
            Button.builder(resetLabel) {
                val target = resolveActiveContributor()
                if (target != null) {
                    runCatching { target.resetDraftsToDefault() }
                } else {
                    for (c in activeContributors) {
                        runCatching { c.resetDraftsToDefault() }
                    }
                }
                rebuildRows()
            }.bounds(startX, btnY, btnW, 20).build()
        )

        addRenderableWidget(
            Button.builder(BusMessages.ui("epiphy.config.button.cancel")) {
                onClose()
            }.bounds(startX + btnW + gap, btnY, btnW, 20).build()
        )

        addRenderableWidget(
            Button.builder(
                BusMessages.ui("epiphy.config.button.save").withStyle(ChatFormatting.AQUA)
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
        val currentSub = resolveActiveContributor()
        if (currentSub == null) {
            // 主界面（Hub）：为每个已安装模块分区生成可点击进入的卡片行
            for (contributor in activeContributors) {
                val probeBuilder = EpiphyConfigSectionBuilder(controlWidth)
                runCatching { contributor.buildOptions(probeBuilder) }
                val title = BusMessages.ui(contributor.categoryTitleKey)
                val enterBtn = Button.builder(
                    BusMessages.ui("epiphy.config.hub.enter").withStyle(ChatFormatting.AQUA)
                ) {
                    switchToSection(contributor.sectionId)
                }.bounds(0, 0, 92, 20).build()
                rows.add(HubCardRow(contributor, title, probeBuilder.entries.size, enterBtn))
            }
        } else {
            // 模块子界面：仅显示当前选中模块的配置项
            rows.add(CategoryRow(currentSub.sectionId, BusMessages.ui(currentSub.categoryTitleKey)))
            val builder = EpiphyConfigSectionBuilder(controlWidth)
            runCatching { currentSub.buildOptions(builder) }
            for (opt in builder.entries) {
                rows.add(OptionRow(opt.label, opt.tooltip, opt.widget))
            }
        }
        contentHeight = rows.sumOf { it.height } + 14
        clampScroll()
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
        val rowWidth = minOf(370, this.width - 28)
        val rowLeft = (this.width - rowWidth) / 2
        val inViewport = mouseY in vTop until vBottom

        guiGraphics.fill(0, vTop, this.width, vBottom, 0x68080C12)

        var hoveredTooltip: Component? = null
        guiGraphics.enableScissor(0, vTop, this.width, vBottom)
        try {
            var curY = vTop + 8 - scrollOffset.roundToInt()
            var optIndex = 0
            for (row in rows) {
                val rBottom = curY + row.height
                if (rBottom >= vTop && curY <= vBottom) {
                    when (row) {
                        is HubCardRow -> {
                            val isHoverCard = inViewport && mouseX in rowLeft..(rowLeft + rowWidth) && mouseY in curY until rBottom
                            val bgCol = if (isHoverCard) 0x7A1E334A else 0x58121B28
                            guiGraphics.fill(rowLeft, curY + 2, rowLeft + rowWidth, rBottom - 2, bgCol)
                            guiGraphics.fill(rowLeft, curY + 2, rowLeft + 3, rBottom - 2, if (isHoverCard) 0xFF66E6FF.toInt() else 0xFF3E8EB0.toInt())
                            guiGraphics.drawString(
                                this.font,
                                row.title,
                                rowLeft + 10,
                                curY + 7,
                                if (isHoverCard) 0xFFFFFF else 0xDCE8F4,
                                true
                            )
                            val countLabel = BusMessages.ui("epiphy.config.hub.optionCount", row.optionCount)
                            guiGraphics.drawString(
                                this.font,
                                countLabel,
                                rowLeft + 10,
                                curY + 19,
                                0x8FA4BA,
                                false
                            )
                            row.enterButton.x = rowLeft + rowWidth - row.enterButton.width - 8
                            row.enterButton.y = curY + 7
                            row.enterButton.render(guiGraphics, if (inViewport) mouseX else -1000, if (inViewport) mouseY else -1000, partialTick)
                            if (isHoverCard) {
                                hoveredTooltip = BusMessages.ui("epiphy.config.hub.cardTooltip", row.title.string)
                            }
                        }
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
                } else {
                    when (row) {
                        is OptionRow -> {
                            row.widget.y = -1000
                            optIndex++
                        }
                        is HubCardRow -> row.enterButton.y = -1000
                        is CategoryRow -> Unit
                    }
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

        val currentSub = resolveActiveContributor()
        val subtitle = if (currentSub != null) {
            BusMessages.ui("epiphy.config.sub.subtitle", BusMessages.ui(currentSub.categoryTitleKey).string)
        } else {
            BusMessages.ui("epiphy.config.hub.subtitle")
        }
        guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, 9, 0xFFFFFF)
        guiGraphics.drawCenteredString(this.font, subtitle, this.width / 2, 23, 0x9AAABB)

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
            val rowWidth = minOf(370, this.width - 28)
            val rowLeft = (this.width - rowWidth) / 2
            var curY = viewportTop() + 8 - scrollOffset.roundToInt()
            for (row in rows) {
                val rBottom = curY + row.height
                when (row) {
                    is HubCardRow -> {
                        if (row.enterButton.mouseClicked(mouseX, mouseY, button)) {
                            return true
                        }
                        if (button == 0 && mouseX >= rowLeft && mouseX <= (rowLeft + rowWidth) && mouseY >= curY && mouseY < rBottom) {
                            switchToSection(row.contributor.sectionId)
                            return true
                        }
                    }
                    is OptionRow -> {
                        if (row.widget.mouseClicked(mouseX, mouseY, button)) {
                            activeDraggingWidget = row.widget
                            return true
                        }
                    }
                    is CategoryRow -> Unit
                }
                curY = rBottom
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
        if (dragging != null) {
            dragging.mouseReleased(mouseX, mouseY, button)
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun onClose() {
        this.minecraft?.setScreen(parent)
    }
}
