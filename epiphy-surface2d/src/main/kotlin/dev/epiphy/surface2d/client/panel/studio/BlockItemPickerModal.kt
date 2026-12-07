// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.tr
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraftforge.registries.ForgeRegistries
import org.lwjgl.glfw.GLFW
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 可视化方块与物品选择器弹窗（真实物品/方块图标网格 + 双语本地化翻译搜索 + Mod 命名空间筛选 + 准星/主手快速拾取）。
 *
 * 已知边界：
 * - 仅在物理客户端运行时扫描 [ForgeRegistries.BLOCKS] 与 [ForgeRegistries.ITEMS] 并按弹窗生命周期缓存，不写入世界存档或发包。
 */
class BlockItemPickerModal(
    private val pickBlocks: Boolean,
    initialId: String,
    private val scissorStack: ScissorStack,
    private val onSelect: (id: String) -> Unit,
    private val onCancel: () -> Unit
) {

    data class PickerEntry(
        val id: String,
        val namespace: String,
        val displayName: String,
        val searchBlob: String,
        val stack: ItemStack
    )

    private val allEntries: List<PickerEntry>
    private val modNamespaces: List<String>
    private var filteredEntries: List<PickerEntry> = emptyList()

    private var searchQuery: String = ""
    private var searchFocused: Boolean = true
    private var searchSelectAll: Boolean = false
    private var selectedModIndex: Int = 0
    private var scrollOffsetRows: Int = 0
    private var selectedId: String = initialId.trim()

    private var modalX = 0
    private var modalY = 0
    private var modalW = 420
    private var modalH = 270
    private var searchX = 0
    private var searchY = 0
    private var searchW = 200
    private var gridX = 0
    private var gridY = 0
    private var gridW = 396
    private var gridH = 160
    private var cols = 12
    private var visibleRows = 5
    private var modBtnBounds = ArrayList<IntArray>()

    companion object {
        @Volatile
        private var cachedBlocks: Pair<List<PickerEntry>, List<String>>? = null

        @Volatile
        private var cachedItems: Pair<List<PickerEntry>, List<String>>? = null

        private fun getOrBuildRegistryCatalog(pickBlocks: Boolean): Pair<List<PickerEntry>, List<String>> {
            val regSize = if (pickBlocks) ForgeRegistries.BLOCKS.entries.size else ForgeRegistries.ITEMS.entries.size
            val existing = if (pickBlocks) cachedBlocks else cachedItems
            if (existing != null && regSize > 0 && existing.first.size >= (regSize / 2)) {
                return existing
            }
            val list = ArrayList<PickerEntry>(max(128, regSize))
            val nsCounts = LinkedHashMap<String, Int>()
            if (pickBlocks) {
                for (entry in ForgeRegistries.BLOCKS.entries) {
                    val rl = entry.key.location()
                    val blk = entry.value
                    val item = blk.asItem()
                    val stack = if (item != Items.AIR) ItemStack(item) else ItemStack.EMPTY
                    val disp = blk.name.string.ifBlank { rl.toString() }
                    val id = rl.toString()
                    val ns = rl.namespace
                    nsCounts[ns] = (nsCounts[ns] ?: 0) + 1
                    list.add(PickerEntry(id, ns, disp, "${disp.lowercase(Locale.ROOT)} ${id.lowercase(Locale.ROOT)}", stack))
                }
            } else {
                for (entry in ForgeRegistries.ITEMS.entries) {
                    val rl = entry.key.location()
                    val item = entry.value
                    if (item == Items.AIR) continue
                    val stack = ItemStack(item)
                    val disp = stack.hoverName.string.ifBlank { rl.toString() }
                    val id = rl.toString()
                    val ns = rl.namespace
                    nsCounts[ns] = (nsCounts[ns] ?: 0) + 1
                    list.add(PickerEntry(id, ns, disp, "${disp.lowercase(Locale.ROOT)} ${id.lowercase(Locale.ROOT)}", stack))
                }
            }
            val built = list.sortedBy { it.id } to (listOf("*") + nsCounts.entries.sortedByDescending { it.value }.map { it.key })
            if (pickBlocks) cachedBlocks = built else cachedItems = built
            return built
        }
    }

    init {
        val (entries, mods) = getOrBuildRegistryCatalog(pickBlocks)
        allEntries = entries
        modNamespaces = mods
        rebuildFilter()
    }

    private fun rebuildFilter() {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        val modNs = modNamespaces.getOrElse(selectedModIndex) { "*" }
        filteredEntries = allEntries.filter { e ->
            (modNs == "*" || e.namespace == modNs) && (q.isEmpty() || q in e.searchBlob)
        }
        val totalRows = (filteredEntries.size + cols - 1) / max(1, cols)
        val maxScroll = max(0, totalRows - visibleRows)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)
    }

    fun render(g: GuiGraphics, font: Font, screenW: Int, screenH: Int, mouseX: Int, mouseY: Int) {
        modalW = min(screenW - 24, 460)
        modalH = min(screenH - 24, 290)
        modalX = (screenW - modalW) / 2
        modalY = (screenH - modalH) / 2

        g.fill(0, 0, screenW, screenH, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, modalX, modalY, modalW, modalH, anchorColor = PanelTheme.ACCENT_ORANGE)
        val titleKey = if (pickBlocks) "epiphy_surface2d.studio.picker.blockTitle" else "epiphy_surface2d.studio.picker.itemTitle"
        g.drawString(font, tr(titleKey), modalX + 10, modalY + 8, PanelTheme.TEXT_INK, false)

        // 右上角：准星方块 / 主手物品快捷拾取按钮
        val quickLabel = tr(if (pickBlocks) "epiphy_surface2d.studio.picker.pickCrosshair" else "epiphy_surface2d.studio.picker.pickMainhand")
        val quickW = min(160, font.width(quickLabel) + 14)
        val quickX = modalX + modalW - quickW - 10
        val quickY = modalY + 5
        drawActionButton(g, font, quickX, quickY, quickW, 16, quickLabel, true, mouseX, mouseY)

        // 搜索框
        searchX = modalX + 10
        searchY = modalY + 24
        searchW = modalW - 20
        g.fill(searchX, searchY, searchX + searchW, searchY + 16, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(
            g,
            searchX,
            searchY,
            searchW,
            16,
            if (searchFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
        )
        val placeholder = tr("epiphy_surface2d.studio.picker.searchHint")
        val txt = if (searchQuery.isEmpty() && !searchFocused) placeholder else (searchQuery + if (searchFocused) "|" else "")
        val txtCol = if (searchQuery.isEmpty() && !searchFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
        g.drawString(font, font.plainSubstrByWidth(txt, searchW - 10), searchX + 5, searchY + 4, txtCol, false)

        // Mod 筛选胶囊（支持任意多命名空间自适应循环切换按钮，消除硬上限截断）
        modBtnBounds.clear()
        var mxCursor = modalX + 10
        val modY = modalY + 44
        val activeModLabel = if (selectedModIndex == 0) tr("epiphy_surface2d.studio.picker.allMods") else modNamespaces.getOrElse(selectedModIndex) { "*" }
        val cycleLbl = "${tr("epiphy_surface2d.studio.picker.allMods")}: $activeModLabel (${selectedModIndex + 1}/${modNamespaces.size})"
        val cycleW = min(160, font.width(cycleLbl) + 14)
        StudioUiPrimitives.drawStudioButton(g, font, mxCursor, modY, cycleW, 14, cycleLbl, primary = false, active = selectedModIndex > 0, enabled = modNamespaces.size > 1, mouseX = mouseX, mouseY = mouseY)
        modBtnBounds.add(intArrayOf(mxCursor, modY, cycleW, 14, -1))
        mxCursor += cycleW + 6
        for ((idx, ns) in modNamespaces.withIndex()) {
            val lbl = if (ns == "*") tr("epiphy_surface2d.studio.picker.allMods") else ns
            val bw = min(90, font.width(lbl) + 12)
            if (mxCursor + bw > modalX + modalW - 10) break
            val sel = idx == selectedModIndex
            val bg = if (sel) PanelTheme.INK_CONSOLE else PanelTheme.PAPER_SUBPANEL
            val fg = if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_BODY
            PanelTheme.drawChamferedBox(g, mxCursor, modY, bw, 14, chamferBottomRight = 3, fillColor = bg, outlineColor = PanelTheme.LINE_CARD_BORDER)
            g.drawString(font, font.plainSubstrByWidth(lbl, bw - 6), mxCursor + 4, modY + 3, fg, false)
            modBtnBounds.add(intArrayOf(mxCursor, modY, bw, 14, idx))
            mxCursor += bw + 4
        }

        // 图标网格
        gridX = modalX + 10
        gridY = modalY + 62
        gridW = modalW - 20
        gridH = modalH - 106
        val slotSize = 22
        cols = max(4, (gridW - 8) / slotSize)
        visibleRows = max(2, gridH / slotSize)
        val totalRows = (filteredEntries.size + cols - 1) / cols
        val maxScroll = max(0, totalRows - visibleRows)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)

        g.fill(gridX, gridY, gridX + gridW, gridY + gridH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, gridX, gridY, gridW, gridH, PanelTheme.LINE_CARD_BORDER)

        var hoveredEntry: PickerEntry? = null
        scissorStack.pushRect(g, gridX + 1, gridY + 1, gridW - 2, gridH - 2)
        try {
            val startIdx = scrollOffsetRows * cols
            val endIdx = min(filteredEntries.size, startIdx + (visibleRows + 1) * cols)
            for (i in startIdx until endIdx) {
                val entry = filteredEntries[i]
                val rel = i - startIdx
                val colIdx = rel % cols
                val rowIdx = rel / cols
                val sx = gridX + 4 + colIdx * slotSize
                val sy = gridY + 4 + rowIdx * slotSize
                val isSelected = entry.id == selectedId
                val isHovered = mouseX in sx until (sx + 20) && mouseY in sy until (sy + 20)
                if (isHovered) hoveredEntry = entry

                val cellBg = when {
                    isSelected -> PanelTheme.ACCENT_ORANGE
                    isHovered -> PanelTheme.PAPER_CARD_HOVER
                    else -> PanelTheme.PAPER_CARD
                }
                g.fill(sx, sy, sx + 20, sy + 20, cellBg)
                PanelTheme.drawOutline(g, sx, sy, 20, 20, if (isSelected) PanelTheme.INK_CONSOLE else PanelTheme.LINE_HAIRLINE)
                if (!entry.stack.isEmpty) {
                    g.renderItem(entry.stack, sx + 2, sy + 2)
                } else {
                    g.drawString(font, "?", sx + 7, sy + 6, PanelTheme.TEXT_CAPTION, false)
                }
            }
        } finally {
            scissorStack.pop(g)
        }

        // 底部悬停/选中说明 + 取消/确认
        val footerY = modalY + modalH - 36
        val activeDisp = hoveredEntry?.let { "${it.displayName} (${it.id})" }
            ?: filteredEntries.firstOrNull { it.id == selectedId }?.let { "${it.displayName} (${it.id})" }
            ?: selectedId
        g.drawString(font, font.plainSubstrByWidth(activeDisp, modalW - 20), modalX + 10, footerY, PanelTheme.TEXT_BODY, false)

        val btnY = modalY + modalH - 22
        val btnW = 68
        val confirmX = modalX + modalW - btnW - 10
        val cancelX = confirmX - btnW - 8
        drawActionButton(g, font, cancelX, btnY, btnW, 16, tr("epiphy_surface2d.panel.footer.cancelBtn"), false, mouseX, mouseY)
        drawActionButton(g, font, confirmX, btnY, btnW, 16, tr("epiphy_surface2d.studio.picker.confirmBtn"), true, mouseX, mouseY)
    }

    private fun drawActionButton(g: GuiGraphics, font: Font, x: Int, y: Int, w: Int, h: Int, label: String, primary: Boolean, mx: Int, my: Int) {
        StudioUiPrimitives.drawStudioButton(g, font, x, y, w, h, label, primary, active = false, enabled = true, mouseX = mx, mouseY = my)
    }

    fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return true
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val prevFocused = searchFocused
        searchFocused = false

        val quickLabel = tr(if (pickBlocks) "epiphy_surface2d.studio.picker.pickCrosshair" else "epiphy_surface2d.studio.picker.pickMainhand")
        val quickW = min(160, Minecraft.getInstance().font.width(quickLabel) + 14)
        val quickX = modalX + modalW - quickW - 10
        val quickY = modalY + 5
        if (mx in quickX until (quickX + quickW) && my in quickY until (quickY + 16)) {
            searchFocused = prevFocused
            pickFromWorldOrHand()
            return true
        }

        if (mx in searchX..(searchX + searchW) && my in searchY..(searchY + 16)) {
            searchFocused = true
            return true
        }
        for (b in modBtnBounds) {
            if (mx in b[0] until (b[0] + b[2]) && my in b[1] until (b[1] + b[3])) {
                selectedModIndex = if (b[4] < 0) (selectedModIndex + 1) % max(1, modNamespaces.size) else b[4]
                scrollOffsetRows = 0
                searchFocused = prevFocused
                rebuildFilter()
                return true
            }
        }
        if (mx in (gridX + 4) until (gridX + gridW) && my in (gridY + 4) until (gridY + gridH)) {
            val slotSize = 22
            val colIdx = (mx - gridX - 4) / slotSize
            val rowIdx = (my - gridY - 4) / slotSize
            if (colIdx in 0 until cols && rowIdx >= 0) {
                val idx = (scrollOffsetRows + rowIdx) * cols + colIdx
                val hit = filteredEntries.getOrNull(idx)
                if (hit != null) {
                    if (selectedId == hit.id) {
                        onSelect(hit.id)
                    } else {
                        selectedId = hit.id
                    }
                    return true
                }
            }
        }
        val btnY = modalY + modalH - 22
        val btnW = 68
        val confirmX = modalX + modalW - btnW - 10
        val cancelX = confirmX - btnW - 8
        if (mx in cancelX until (cancelX + btnW) && my in btnY until (btnY + 16)) {
            onCancel()
            return true
        }
        if (mx in confirmX until (confirmX + btnW) && my in btnY until (btnY + 16)) {
            if (selectedId.isNotBlank()) onSelect(selectedId) else onCancel()
            return true
        }
        return true
    }

    private fun pickFromWorldOrHand() {
        val mc = Minecraft.getInstance()
        if (pickBlocks) {
            val hit = mc.hitResult
            val level = mc.level
            if (hit is BlockHitResult && hit.type == HitResult.Type.BLOCK && level != null) {
                val blk = level.getBlockState(hit.blockPos).block
                val rl = ForgeRegistries.BLOCKS.getKey(blk)
                if (rl != null) {
                    onSelect(rl.toString())
                }
            }
        } else {
            val stack = mc.player?.mainHandItem ?: ItemStack.EMPTY
            if (!stack.isEmpty) {
                val rl = ForgeRegistries.ITEMS.getKey(stack.item)
                if (rl != null) {
                    onSelect(rl.toString())
                }
            }
        }
    }

    fun mouseScrolled(delta: Double): Boolean {
        val totalRows = (filteredEntries.size + cols - 1) / max(1, cols)
        val maxScroll = max(0, totalRows - visibleRows)
        val step = if (delta > 0) -1 else 1
        scrollOffsetRows = (scrollOffsetRows + step).coerceIn(0, maxScroll)
        return true
    }

    fun charTyped(codePoint: Char): Boolean {
        if (!searchFocused) return false
        if (SharedConstants.isAllowedChatCharacter(codePoint)) {
            searchQuery = ((if (searchSelectAll) "" else searchQuery) + codePoint).take(96)
            searchSelectAll = false
            scrollOffsetRows = 0
            rebuildFilter()
        }
        return true
    }

    fun keyPressed(keyCode: Int): Boolean {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            onCancel()
            return true
        }
        if (!searchFocused) return true
        when {
            keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                searchQuery = if (searchSelectAll) "" else searchQuery.dropLast(1)
                searchSelectAll = false
                scrollOffsetRows = 0
                rebuildFilter()
            }
            Screen.isSelectAll(keyCode) -> searchSelectAll = true
            Screen.isPaste(keyCode) -> {
                val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
                searchQuery = ((if (searchSelectAll) "" else searchQuery) + pasted).take(96)
                searchSelectAll = false
                scrollOffsetRows = 0
                rebuildFilter()
            }
            keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                if (selectedId.isNotBlank()) onSelect(selectedId)
            }
        }
        return true
    }
}
