// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelMotionController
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
        val stack: ItemStack,
        val hasItemIcon: Boolean = !stack.isEmpty
    )

    private val motion = PanelMotionController()
    private val wipeScratch = FloatArray(2)
    private val modScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    private val gridScrollbar = PanelIndustrialWidgets.PanelScrollbar()

    private val allEntries: List<PickerEntry>
    private val modNamespaces: List<String>
    private val modTotalCounts: Map<String, Int>
    private var filteredMods: List<Pair<String, Int>> = emptyList()
    private var filteredEntries: List<PickerEntry> = emptyList()

    private var searchQuery: String = ""
    enum class GridViewMode { SCROLL_LIST, PAGED_GRID }

    private var gridViewMode: GridViewMode = GridViewMode.SCROLL_LIST
    private var currentGridPage: Int = 0
    private var modFilterQuery: String = ""
    private var focusedField: Int = 0 // 0=search, 1=modFilter, -1=none
    private var searchSelectAll: Boolean = false
    private var selectedModNs: String = "*"
    private var hideTechnicalNoItem: Boolean = pickBlocks
    private var modScrollOffset: Int = 0
    private var scrollOffsetRows: Int = 0
    private var selectedId: String = initialId.trim()

    private var modalX = 0
    private var modalY = 0
    private var modalW = 540
    private var modalH = 312
    private var sideX = 0
    private var sideY = 0
    private var sideW = 140
    private var sideH = 220
    private var modSearchX = 0
    private var modSearchY = 0
    private var modSearchW = 128
    private var modListY = 0
    private var modListH = 180
    private var modVisibleRows = 8
    private var searchX = 0
    private var searchY = 0
    private var searchW = 200
    private var viewModeBtnX = 0
    private var viewModeBtnY = 0
    private var viewModeBtnW = 62
    private var techBtnX = 0
    private var techBtnY = 0
    private var techBtnW = 72
    private var pagePrevBounds = IntArray(4)
    private var pageNextBounds = IntArray(4)
    private var gridX = 0
    private var gridY = 0
    private var gridW = 360
    private var gridH = 190
    private var cols = 14
    private var visibleRows = 7
    private var modBtnBounds = ArrayList<IntArray>() // x, y, w, h, filteredModIdx

    companion object {
        @Volatile
        private var cachedBlocks: Pair<List<PickerEntry>, List<String>>? = null

        @Volatile
        private var cachedItems: Pair<List<PickerEntry>, List<String>>? = null

        /**
         * 计算分页网格切片，返回 `(clampedPageIndex, totalPages, startIndex)`（页码自 `0` 计）。
         */
        @JvmStatic
        fun computePageSlice(totalItems: Int, pageSize: Int, requestedPage: Int): Triple<Int, Int, Int> {
            val safeSize = max(1, pageSize)
            val totalPages = max(1, (max(0, totalItems) + safeSize - 1) / safeSize)
            val clamped = requestedPage.coerceIn(0, totalPages - 1)
            return Triple(clamped, totalPages, clamped * safeSize)
        }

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
        val counts = LinkedHashMap<String, Int>()
        counts["*"] = entries.size
        for (e in entries) {
            counts[e.namespace] = (counts[e.namespace] ?: 0) + 1
        }
        modTotalCounts = counts
        rebuildFilter()
    }

    private fun rebuildFilter() {
        val mq = modFilterQuery.trim().lowercase(Locale.ROOT)
        filteredMods = modNamespaces.mapNotNull { ns ->
            val cnt = modTotalCounts[ns] ?: 0
            if (ns == "*" || mq.isEmpty() || ns.lowercase(Locale.ROOT).contains(mq)) {
                ns to cnt
            } else {
                null
            }
        }
        val modMaxScr = max(0, filteredMods.size - modVisibleRows)
        modScrollOffset = modScrollOffset.coerceIn(0, modMaxScr)

        val q = searchQuery.trim().lowercase(Locale.ROOT)
        filteredEntries = allEntries.filter { e ->
            (!hideTechnicalNoItem || e.hasItemIcon) &&
                (selectedModNs == "*" || e.namespace == selectedModNs) &&
                (q.isEmpty() || q in e.searchBlob)
        }
        val totalRows = (filteredEntries.size + cols - 1) / max(1, cols)
        val maxScroll = max(0, totalRows - visibleRows)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)
        val (clampedPage, _, _) = computePageSlice(filteredEntries.size, max(1, cols * visibleRows), currentGridPage)
        currentGridPage = clampedPage
    }

    fun render(g: GuiGraphics, font: Font, screenW: Int, screenH: Int, mouseX: Int, mouseY: Int) {
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = 0.0,
            targetTabW = 0.0,
            targetScrollY = 0.0,
            toastVisible = false
        )
        modalW = min(screenW - 24, 548)
        modalH = min(screenH - 24, 316)
        modalX = (screenW - modalW) / 2
        modalY = (screenH - modalH) / 2

        g.fill(0, 0, screenW, screenH, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, modalX, modalY, modalW, modalH, anchorColor = PanelTheme.ACCENT_ORANGE)
        val titleKey = if (pickBlocks) "epiphy_surface2d.studio.picker.blockTitle" else "epiphy_surface2d.studio.picker.itemTitle"
        g.drawString(font, tr(titleKey), modalX + 10, modalY + 8, PanelTheme.TEXT_INK, false)

        // 右上角：准星方块 / 主手物品快速拾取按钮 + × 关闭按钮
        val closeX = modalX + modalW - 26
        val closeY = modalY + 5
        drawActionButton(g, font, "picker.close", closeX, closeY, 16, 16, "×", false, mouseX, mouseY)

        val quickLabel = tr(if (pickBlocks) "epiphy_surface2d.studio.picker.pickCrosshair" else "epiphy_surface2d.studio.picker.pickMainhand")
        val quickW = min(160, font.width(quickLabel) + 14)
        val quickX = closeX - quickW - 6
        val quickY = modalY + 5
        drawActionButton(g, font, "picker.quick", quickX, quickY, quickW, 16, quickLabel, true, mouseX, mouseY)

        // 左侧纯 Mod 筛选搜索 + 完整 Mod 列表（移除反直觉切 Mod 左右箭头，左右箭头专属右侧方块/物品分页模式）
        modBtnBounds.clear()
        sideX = modalX + 10
        sideY = modalY + 26
        sideW = min(148, max(112, (modalW * 0.27f).roundToInt()))
        sideH = modalH - 68

        modSearchX = sideX
        modSearchY = sideY
        modSearchW = sideW
        g.fill(modSearchX, modSearchY, modSearchX + modSearchW, modSearchY + 16, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(g, modSearchX, modSearchY, modSearchW, 16, if (focusedField == 1) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER)
        val modPh = tr("epiphy_surface2d.studio.picker.modSearchHint")
        val modDisp = if (modFilterQuery.isEmpty() && focusedField != 1) modPh else (modFilterQuery + if (focusedField == 1) "|" else "")
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, modDisp, modSearchW - 8), modSearchX + 4, modSearchY + 4, if (modFilterQuery.isEmpty() && focusedField != 1) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK, false)

        modListY = modSearchY + 20
        modListH = max(40, sideY + sideH - modListY)
        val modRowH = 16
        modVisibleRows = max(2, modListH / modRowH)
        val maxModScroll = max(0, filteredMods.size - modVisibleRows)
        modScrollOffset = modScrollOffset.coerceIn(0, maxModScroll)

        g.fill(sideX, modListY, sideX + sideW, modListY + modListH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, sideX, modListY, sideW, modListH, PanelTheme.LINE_CARD_BORDER)
        val modInnerW = sideW - 9
        scissorStack.pushRect(g, sideX + 1, modListY + 1, modInnerW - 1, modListH - 2)
        try {
            val endMod = min(filteredMods.size, modScrollOffset + modVisibleRows + 1)
            for (i in modScrollOffset until endMod) {
                val (ns, cnt) = filteredMods[i]
                val ry = modListY + 2 + (i - modScrollOffset) * modRowH
                val sel = ns == selectedModNs
                val hov = mouseX in sideX until (sideX + modInnerW) && mouseY in ry until (ry + modRowH - 1)
                val bg = when {
                    sel -> PanelTheme.INK_CONSOLE
                    hov -> PanelTheme.PAPER_CARD_HOVER
                    else -> PanelTheme.PAPER_CARD
                }
                g.fill(sideX + 2, ry, sideX + modInnerW, ry + modRowH - 1, bg)
                val snapHv = motion.widgetSnapHover("picker.mod.$i", hov)
                val shiftX = PanelIndustrialWidgets.drawSnapDropBar(
                    g = g,
                    barX = sideX + 2,
                    barY = ry,
                    barMaxH = modRowH - 1,
                    snapProgress = snapHv,
                    selected = sel,
                    hoverColor = PanelTheme.ACCENT_ORANGE,
                    maxShiftPx = 3f
                )
                val nsDisp = if (ns == "*") tr("epiphy_surface2d.studio.picker.allMods") else ns
                val cntStr = cnt.toString()
                val cntW = font.width(cntStr)
                g.drawString(font, PanelIndustrialWidgets.ellipsize(font, nsDisp, modInnerW - cntW - 12 - shiftX), sideX + 5 + shiftX, ry + 3, if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK, false)
                g.drawString(font, cntStr, sideX + modInnerW - cntW - 3, ry + 3, if (sel) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_CAPTION, false)
                modBtnBounds.add(intArrayOf(sideX + 2, ry, modInnerW - 2, modRowH - 1, i))
            }
        } finally {
            g.flush()
            scissorStack.pop(g)
        }
        modScrollbar.render(
            g = g,
            x = sideX + sideW - 7,
            y = modListY + 2,
            trackH = modListH - 4,
            viewportH = modVisibleRows,
            contentH = max(modVisibleRows, filteredMods.size),
            scrollY = modScrollOffset.toDouble(),
            mouseX = mouseX,
            mouseY = mouseY
        )

        // 右栏顶部：搜索框 + 并行视图切换（滚动列表 / 分页网格）+ 技术方块过滤切换
        val rightColX = sideX + sideW + 8
        val rightColW = modalX + modalW - 10 - rightColX
        val viewLbl = tr(if (gridViewMode == GridViewMode.SCROLL_LIST) "epiphy_surface2d.studio.picker.viewScroll" else "epiphy_surface2d.studio.picker.viewPaged")
        viewModeBtnW = min(84, font.width(viewLbl) + 14)

        val techLabel = if (pickBlocks) {
            tr(if (hideTechnicalNoItem) "epiphy_surface2d.studio.picker.techHidden" else "epiphy_surface2d.studio.picker.techShown")
        } else ""
        techBtnW = if (pickBlocks) min(96, font.width(techLabel) + 14) else 0

        val toolsTotalW = viewModeBtnW + (if (techBtnW > 0) techBtnW + 4 else 0)
        techBtnY = sideY
        techBtnX = rightColX + rightColW - techBtnW
        viewModeBtnY = sideY
        viewModeBtnX = rightColX + rightColW - toolsTotalW

        searchX = rightColX
        searchY = sideY
        searchW = max(60, rightColW - toolsTotalW - 6)
        g.fill(searchX, searchY, searchX + searchW, searchY + 16, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(
            g,
            searchX,
            searchY,
            searchW,
            16,
            if (focusedField == 0) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
        )
        val placeholder = tr("epiphy_surface2d.studio.picker.searchHint")
        val txt = if (searchQuery.isEmpty() && focusedField != 0) placeholder else (searchQuery + if (focusedField == 0) "|" else "")
        val txtCol = if (searchQuery.isEmpty() && focusedField != 0) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, txt, searchW - 10), searchX + 5, searchY + 4, txtCol, false)

        drawActionButton(g, font, "picker.viewMode", viewModeBtnX, viewModeBtnY, viewModeBtnW, 16, viewLbl, gridViewMode == GridViewMode.PAGED_GRID, mouseX, mouseY)
        if (techBtnW > 0) {
            drawActionButton(g, font, "picker.tech", techBtnX, techBtnY, techBtnW, 16, techLabel, !hideTechnicalNoItem, mouseX, mouseY)
        }

        // 右栏图标网格（根据并行视图模式渲染：SCROLL_LIST 滚动条 vs PAGED_GRID 左右页码翻页）
        val pagerBarH = if (gridViewMode == GridViewMode.PAGED_GRID) 20 else 0
        gridX = rightColX
        gridY = sideY + 20
        gridW = rightColW
        gridH = sideH - 20 - pagerBarH
        val slotSize = 22
        val innerGridW = if (gridViewMode == GridViewMode.SCROLL_LIST) (gridW - 12) else (gridW - 6)
        cols = max(4, (innerGridW - 4) / slotSize)
        visibleRows = max(2, (gridH - 6) / slotSize)
        val totalRows = (filteredEntries.size + cols - 1) / cols
        val maxScroll = max(0, totalRows - visibleRows)
        scrollOffsetRows = scrollOffsetRows.coerceIn(0, maxScroll)

        val pageSize = max(1, cols * visibleRows)
        val (clampedPage, totalPages, pageStartIdx) = computePageSlice(filteredEntries.size, pageSize, currentGridPage)
        currentGridPage = clampedPage

        g.fill(gridX, gridY, gridX + gridW, gridY + gridH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, gridX, gridY, gridW, gridH, PanelTheme.LINE_CARD_BORDER)

        var hoveredEntry: PickerEntry? = null
        if (filteredEntries.isEmpty()) {
            g.drawString(font, PanelIndustrialWidgets.ellipsize(font, tr("epiphy_surface2d.studio.picker.emptyGrid"), innerGridW - 8), gridX + 8, gridY + 10, PanelTheme.TEXT_CAPTION, false)
        } else {
            val clipW = if (gridViewMode == GridViewMode.SCROLL_LIST) (gridW - 10) else (gridW - 2)
            scissorStack.pushRect(g, gridX + 1, gridY + 1, clipW, gridH - 2)
            try {
                val startIdx = if (gridViewMode == GridViewMode.PAGED_GRID) pageStartIdx else (scrollOffsetRows * cols)
                val endIdx = if (gridViewMode == GridViewMode.PAGED_GRID) {
                    min(filteredEntries.size, pageStartIdx + pageSize)
                } else {
                    min(filteredEntries.size, startIdx + (visibleRows + 1) * cols)
                }
                for (i in startIdx until endIdx) {
                    val entry = filteredEntries[i]
                    val rel = i - startIdx
                    val colIdx = rel % cols
                    val rowIdx = rel / cols
                    val sx = gridX + 4 + colIdx * slotSize
                    val sy = gridY + 4 + rowIdx * slotSize
                    val isSelected = entry.id == selectedId
                    val isHovered = mouseX in sx until (sx + 20) && mouseY in sy until (sy + 20) && mouseY < gridY + gridH - 2
                    if (isHovered) hoveredEntry = entry

                    val cellBg = when {
                        isSelected -> PanelTheme.ACCENT_ORANGE
                        isHovered -> PanelTheme.PAPER_CARD_HOVER
                        else -> PanelTheme.PAPER_CARD
                    }
                    g.fill(sx, sy, sx + 20, sy + 20, cellBg)
                    PanelTheme.drawOutline(g, sx, sy, 20, 20, if (isSelected) PanelTheme.INK_CONSOLE else PanelTheme.LINE_HAIRLINE)
                    if (entry.hasItemIcon) {
                        g.renderItem(entry.stack, sx + 2, sy + 2)
                    } else {
                        val badge = entry.id.substringAfter(':').take(3).uppercase(Locale.ROOT)
                        g.fill(sx + 2, sy + 4, sx + 18, sy + 16, PanelTheme.PAPER_SUBPANEL)
                        g.drawCenteredString(font, badge, sx + 10, sy + 6, PanelTheme.TEXT_CAPTION)
                    }
                }
            } finally {
                // 必须在弹栈前冲刷合批，防止 Z=+150 物品图标溢出遮罩穿透搜索栏
                g.flush()
                scissorStack.pop(g)
            }
        }
        if (gridViewMode == GridViewMode.SCROLL_LIST) {
            gridScrollbar.render(
                g = g,
                x = gridX + gridW - 8,
                y = gridY + 2,
                trackH = gridH - 4,
                viewportH = visibleRows,
                contentH = max(visibleRows, totalRows),
                scrollY = scrollOffsetRows.toDouble(),
                mouseX = mouseX,
                mouseY = mouseY
            )
            pagePrevBounds = IntArray(4)
            pageNextBounds = IntArray(4)
        } else {
            val py = gridY + gridH + 3
            val arrowW = 24
            drawActionButton(g, font, "picker.pagePrev", gridX, py, arrowW, 15, "<", false, mouseX, mouseY)
            pagePrevBounds = intArrayOf(gridX, py, arrowW, 15)
            drawActionButton(g, font, "picker.pageNext", gridX + gridW - arrowW, py, arrowW, 15, ">", false, mouseX, mouseY)
            pageNextBounds = intArrayOf(gridX + gridW - arrowW, py, arrowW, 15)
            val pgTxt = tr("epiphy_surface2d.studio.picker.pageFmt", clampedPage + 1, totalPages)
            g.drawCenteredString(font, pgTxt, gridX + gridW / 2, py + 4, PanelTheme.TEXT_INK)
        }

        // 底部悬停/选中说明 + 取消/确认
        val footerY = modalY + modalH - 36
        val activeDisp = hoveredEntry?.let { "${it.displayName} (${it.id})" }
            ?: filteredEntries.firstOrNull { it.id == selectedId }?.let { "${it.displayName} (${it.id})" }
            ?: selectedId
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, activeDisp, modalW - 20), modalX + 10, footerY, PanelTheme.TEXT_BODY, false)

        val btnY = modalY + modalH - 22
        val btnW = 68
        val confirmX = modalX + modalW - btnW - 10
        val cancelX = confirmX - btnW - 8
        drawActionButton(g, font, "picker.cancel", cancelX, btnY, btnW, 16, tr("epiphy_surface2d.panel.footer.cancelBtn"), false, mouseX, mouseY)
        drawActionButton(g, font, "picker.confirm", confirmX, btnY, btnW, 16, tr("epiphy_surface2d.studio.picker.confirmBtn"), true, mouseX, mouseY)
    }

    private fun drawActionButton(
        g: GuiGraphics,
        font: Font,
        id: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        primary: Boolean,
        mx: Int,
        my: Int
    ) {
        val hov = mx in x until (x + w) && my in y until (y + h)
        PanelIndustrialWidgets.drawChamferButton(
            g = g,
            font = font,
            motion = motion,
            wipeSpanScratch = wipeScratch,
            id = id,
            label = label,
            x = x,
            y = y,
            w = w,
            h = h,
            hovered = hov,
            primary = primary
        )
    }

    fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return true
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (mx < modalX - 6 || mx > modalX + modalW + 6 || my < modalY - 6 || my > modalY + modalH + 6) {
            onCancel()
            return true
        }
        val closeX = modalX + modalW - 26
        if (mx in closeX until (closeX + 16) && my in (modalY + 5) until (modalY + 21)) {
            onCancel()
            return true
        }
        val prevFocused = focusedField

        if (modScrollbar.mouseClicked(mouseX, mouseY, modScrollOffset.toDouble()) { next ->
                val maxMod = max(0, filteredMods.size - modVisibleRows)
                modScrollOffset = next.roundToInt().coerceIn(0, maxMod)
            }
        ) {
            return true
        }
        if (gridViewMode == GridViewMode.SCROLL_LIST && gridScrollbar.mouseClicked(mouseX, mouseY, scrollOffsetRows.toDouble()) { next ->
                val totalRows = (filteredEntries.size + cols - 1) / max(1, cols)
                val maxScroll = max(0, totalRows - visibleRows)
                scrollOffsetRows = next.roundToInt().coerceIn(0, maxScroll)
            }
        ) {
            return true
        }

        if (mx in viewModeBtnX until (viewModeBtnX + viewModeBtnW) && my in viewModeBtnY until (viewModeBtnY + 16)) {
            gridViewMode = if (gridViewMode == GridViewMode.SCROLL_LIST) GridViewMode.PAGED_GRID else GridViewMode.SCROLL_LIST
            scrollOffsetRows = 0
            currentGridPage = 0
            return true
        }
        if (gridViewMode == GridViewMode.PAGED_GRID) {
            val pageSize = max(1, cols * visibleRows)
            val totalPages = max(1, (filteredEntries.size + pageSize - 1) / pageSize)
            if (pagePrevBounds[2] > 0 && mx in pagePrevBounds[0] until (pagePrevBounds[0] + pagePrevBounds[2]) &&
                my in pagePrevBounds[1] until (pagePrevBounds[1] + pagePrevBounds[3])
            ) {
                currentGridPage = (currentGridPage - 1 + totalPages) % totalPages
                return true
            }
            if (pageNextBounds[2] > 0 && mx in pageNextBounds[0] until (pageNextBounds[0] + pageNextBounds[2]) &&
                my in pageNextBounds[1] until (pageNextBounds[1] + pageNextBounds[3])
            ) {
                currentGridPage = (currentGridPage + 1) % totalPages
                return true
            }
        }

        val quickLabel = tr(if (pickBlocks) "epiphy_surface2d.studio.picker.pickCrosshair" else "epiphy_surface2d.studio.picker.pickMainhand")
        val quickW = min(160, Minecraft.getInstance().font.width(quickLabel) + 14)
        val quickX = modalX + modalW - 26 - quickW - 6
        val quickY = modalY + 5
        if (mx in quickX until (quickX + quickW) && my in quickY until (quickY + 16)) {
            pickFromWorldOrHand()
            return true
        }

        if (techBtnW > 0 && mx in techBtnX until (techBtnX + techBtnW) && my in techBtnY until (techBtnY + 16)) {
            hideTechnicalNoItem = !hideTechnicalNoItem
            scrollOffsetRows = 0
            rebuildFilter()
            return true
        }

        if (mx in searchX..(searchX + searchW) && my in searchY..(searchY + 16)) {
            focusedField = 0
            searchSelectAll = false
            return true
        }
        if (mx in modSearchX..(modSearchX + modSearchW) && my in modSearchY..(modSearchY + 15)) {
            focusedField = 1
            searchSelectAll = false
            return true
        }

        focusedField = -1
        for (b in modBtnBounds) {
            if (mx in b[0] until (b[0] + b[2]) && my in b[1] until (b[1] + b[3])) {
                val picked = filteredMods.getOrNull(b[4])?.first
                if (picked != null) {
                    selectedModNs = picked
                    scrollOffsetRows = 0
                    currentGridPage = 0
                    rebuildFilter()
                }
                focusedField = prevFocused
                return true
            }
        }
        val gridRightBound = if (gridViewMode == GridViewMode.SCROLL_LIST) (gridX + gridW - 10) else (gridX + gridW - 2)
        if (mx in (gridX + 4) until gridRightBound && my in (gridY + 4) until (gridY + gridH)) {
            val slotSize = 22
            val colIdx = (mx - gridX - 4) / slotSize
            val rowIdx = (my - gridY - 4) / slotSize
            if (colIdx in 0 until cols && rowIdx in 0 until visibleRows) {
                val baseIdx = if (gridViewMode == GridViewMode.PAGED_GRID) {
                    currentGridPage * max(1, cols * visibleRows)
                } else {
                    scrollOffsetRows * cols
                }
                val idx = baseIdx + rowIdx * cols + colIdx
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

    fun mouseDragged(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return false
        if (modScrollbar.dragging) {
            modScrollbar.mouseDragged(mouseY) { next ->
                val maxMod = max(0, filteredMods.size - modVisibleRows)
                modScrollOffset = next.roundToInt().coerceIn(0, maxMod)
            }
            return true
        }
        if (gridScrollbar.dragging) {
            gridScrollbar.mouseDragged(mouseY) { next ->
                val totalRows = (filteredEntries.size + cols - 1) / max(1, cols)
                val maxScroll = max(0, totalRows - visibleRows)
                scrollOffsetRows = next.roundToInt().coerceIn(0, maxScroll)
            }
            return true
        }
        return false
    }

    fun mouseReleased() {
        modScrollbar.mouseReleased()
        gridScrollbar.mouseReleased()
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

    @JvmOverloads
    fun mouseScrolled(delta: Double, mouseX: Double = (gridX + 10).toDouble(), mouseY: Double = (gridY + 10).toDouble()): Boolean {
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        val step = if (delta > 0) -1 else 1
        if (mx in sideX..(sideX + sideW) && my in modListY..(modListY + modListH)) {
            val maxMod = max(0, filteredMods.size - modVisibleRows)
            modScrollOffset = (modScrollOffset + step).coerceIn(0, maxMod)
            return true
        }
        if (gridViewMode == GridViewMode.PAGED_GRID) {
            val pageSize = max(1, cols * visibleRows)
            val totalPages = max(1, (filteredEntries.size + pageSize - 1) / pageSize)
            currentGridPage = (currentGridPage + step).coerceIn(0, totalPages - 1)
            return true
        }
        val totalRows = (filteredEntries.size + cols - 1) / max(1, cols)
        val maxScroll = max(0, totalRows - visibleRows)
        scrollOffsetRows = (scrollOffsetRows + step).coerceIn(0, maxScroll)
        return true
    }

    fun charTyped(codePoint: Char): Boolean {
        if (focusedField < 0) return false
        if (SharedConstants.isAllowedChatCharacter(codePoint)) {
            if (focusedField == 1) {
                modFilterQuery = ((if (searchSelectAll) "" else modFilterQuery) + codePoint).take(64)
                modScrollOffset = 0
            } else {
                searchQuery = ((if (searchSelectAll) "" else searchQuery) + codePoint).take(96)
                scrollOffsetRows = 0
            }
            searchSelectAll = false
            rebuildFilter()
        }
        return true
    }

    fun keyPressed(keyCode: Int): Boolean {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            onCancel()
            return true
        }
        if (focusedField < 0) return true
        when {
            keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                if (focusedField == 1) {
                    modFilterQuery = if (searchSelectAll) "" else modFilterQuery.dropLast(1)
                    modScrollOffset = 0
                } else {
                    searchQuery = if (searchSelectAll) "" else searchQuery.dropLast(1)
                    scrollOffsetRows = 0
                }
                searchSelectAll = false
                rebuildFilter()
            }
            Screen.isSelectAll(keyCode) -> searchSelectAll = true
            Screen.isPaste(keyCode) -> {
                val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
                if (focusedField == 1) {
                    modFilterQuery = ((if (searchSelectAll) "" else modFilterQuery) + pasted).take(64)
                    modScrollOffset = 0
                } else {
                    searchQuery = ((if (searchSelectAll) "" else searchQuery) + pasted).take(96)
                    scrollOffsetRows = 0
                }
                searchSelectAll = false
                rebuildFilter()
            }
            keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                if (selectedId.isNotBlank()) onSelect(selectedId)
            }
        }
        return true
    }
}
