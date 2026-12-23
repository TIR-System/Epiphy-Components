// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import com.mojang.blaze3d.platform.InputConstants
import com.mojang.blaze3d.systems.RenderSystem
import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.ControlPanelRegistry
import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelHealthRow
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelTopologyPivotLink
import dev.epiphy.api.panel.PanelTopologyViewMode
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.client.config.EpiphyPanelHostBridge
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.client.util.withPose
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.surface2d.client.EpiphySurface2DClientBootstrap
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.TextOutlineMode
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.resources.DefaultPlayerSkin
import org.joml.Matrix4f
import org.lwjgl.glfw.GLFW
import java.util.Locale
import java.util.UUID
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin


/**
 * 控制台「注入拓扑」子页渲染扩展（从 [EpiphyControlPanelScreen] 拆出：EOM 受管注入链与 Mixin 宿主共存图、画布浮层、侧抽屉与台账表）。
 *
 * 已知边界：
 * - 节点拖拽、相机缩放与侧抽屉滚动边界状态由 [EpiphyControlPanelScreen] 持有；静态字节码结构视图与运行期槽位开关严格区分。
 */
internal fun EpiphyControlPanelScreen.navigateToTopologyPivot(link: PanelTopologyPivotLink) {
    if (viewModel.navigateToPivot(link)) {
        graphCamera.snapReset()
        motion.triggerSubViewTransition(direction = 1)
    }
}

internal fun EpiphyControlPanelScreen.renderTopologyPage(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    mouseX: Int,
    mouseY: Int
): Int {
    val providers = viewModel.activeTopologyProviders
    if (providers.isEmpty()) {
        g.drawString(panelFont, tr("epiphy_surface2d.panel.eom.emptyTargets"), x + 4, y + 12, PanelTheme.TEXT_BODY, false)
        return h
    }

    val activeProvider = viewModel.currentTopologyProvider() ?: providers.first()
    val topH = 22

    // 1. 顶部工具栏：右侧固定分组框（刷新 | 附加导出 | 复制 JSON，不支持时置灰防位移）-> 左侧数据源与视图分段器
    val copyLabel = tr("epiphy_surface2d.panel.eom.copyJsonBtn")
    val copyW = panelFont.width(copyLabel) + 12
    val extraAct = activeProvider.toolbarActions().firstOrNull()
    val extraLabel = if (extraAct != null) tr(extraAct.labelKey) else tr("epiphy_surface2d.panel.topo.extraPlaceholderBtn")
    val extraW = panelFont.width(extraLabel) + 12
    val refreshLabel = tr("epiphy_surface2d.panel.eom.refreshBtn")
    val refreshW = panelFont.width(refreshLabel) + 12

    val groupTotalW = refreshW + 3 + extraW + 3 + copyW + 6
    val groupX = x + w - groupTotalW
    PanelTheme.drawChamferedBox(
        g = g,
        x = groupX,
        y = y,
        w = groupTotalW,
        h = topH,
        chamferBottomRight = 4,
        fillColor = PanelTheme.PAPER_CARD,
        outlineColor = PanelTheme.LINE_CARD_BORDER
    )
    var grpCursor = groupX + 3
    drawInteractiveChamferButton(g, "topo.refresh", refreshLabel, grpCursor, y + 2, refreshW, 18, mouseX, mouseY, primary = false) {
        viewModel.refreshTopologyProviders()
        viewModel.postToast(true, "epiphy_surface2d.panel.toast.eomRefreshed")
    }
    grpCursor += refreshW + 3
    drawInteractiveChamferButton(
        g = g,
        id = "topo.tb.extra",
        label = extraLabel,
        x = grpCursor,
        y = y + 2,
        w = extraW,
        h = 18,
        mouseX = mouseX,
        mouseY = mouseY,
        primary = false,
        enabled = extraAct != null,
        tooltipKey = extraAct?.tooltipKey
    ) {
        if (extraAct != null) {
            val fb = runCatching { extraAct.onInvoke() }.getOrElse {
                PanelActionFeedback(false, "epiphy_surface2d.panel.toast.actionFailed")
            }
            viewModel.postFeedback(fb)
        }
    }
    grpCursor += extraW + 3
    drawInteractiveChamferButton(
        g = g,
        id = "topo.copy",
        label = copyLabel,
        x = grpCursor,
        y = y + 2,
        w = copyW,
        h = 18,
        mouseX = mouseX,
        mouseY = mouseY,
        primary = false,
        enabled = activeProvider.supportsClipboardExport
    ) {
        val txt = activeProvider.exportClipboardText().orEmpty()
        Minecraft.getInstance().keyboardHandler.clipboard = txt
        viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
    }
    val rightCursor = groupX - 6

    // 左侧数据源分段器
    val selProvIdx = providers.indexOfFirst { it.providerId == activeProvider.providerId }.coerceAtLeast(0)
    val provSegW = min(max(96, providers.size * 86), max(96, (rightCursor - x) / 2))
    renderSegmentedSelector(
        g = g,
        controlId = "topo.providers",
        x = x,
        y = y,
        w = provSegW,
        h = topH,
        labels = providers.map { tr(it.tabLabelKey) },
        selectedIndex = selProvIdx,
        enabled = true,
        mouseX = mouseX,
        mouseY = mouseY
    ) { idx ->
        viewModel.selectTopologyProviderByIndex(idx)
        topologyListScrollY = 0.0
        graphCamera.snapReset()
        motion.triggerSubViewTransition(direction = 1)
    }

    // 一级视图模式分段器：[清单列表] | [整体结构] | [单点聚焦链]
    val viewSegX = x + provSegW + 6
    val viewSegW = min(max(138, rightCursor - viewSegX), 216)
    val modeIdx = when (viewModel.topologyViewMode) {
        PanelTopologyViewMode.LIST_LEDGER -> 0
        PanelTopologyViewMode.GLOBAL_GRAPH -> 1
        PanelTopologyViewMode.FOCUSED_CHAIN, PanelTopologyViewMode.MOD_FOOTPRINT -> 2
    }
    if (rightCursor - viewSegX >= 96) {
        renderSegmentedSelector(
            g = g,
            controlId = "topo.viewMode",
            x = viewSegX,
            y = y,
            w = viewSegW,
            h = topH,
            labels = listOf(
                tr("epiphy_surface2d.panel.topo.mode.list"),
                tr("epiphy_surface2d.panel.topo.mode.global"),
                tr("epiphy_surface2d.panel.topo.mode.chain")
            ),
            selectedIndex = modeIdx,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            val targetMode = when (idx) {
                0 -> PanelTopologyViewMode.LIST_LEDGER
                1 -> PanelTopologyViewMode.GLOBAL_GRAPH
                else -> PanelTopologyViewMode.FOCUSED_CHAIN
            }
            if (viewModel.topologyViewMode != targetMode) {
                viewModel.setTopologyViewMode(targetMode)
                graphCamera.snapReset()
                motion.triggerSubViewTransition(direction = if (idx >= modeIdx) 1 else -1)
            } else if (targetMode == PanelTopologyViewMode.GLOBAL_GRAPH) {
                graphCamera.snapReset()
            }
        }
    }

    // 2. 次级面包屑与上下文工具条（[← 返回] + 路径指示 + 搜索框 / 相邻目标切换 / 适应画布）
    val breadY = y + topH + 5
    val breadH = 20
    var breadLeft = x
    val canBack = viewModel.canNavigateBack()
    val backLabel = tr("epiphy_surface2d.panel.topo.backBtn")
    val backW = panelFont.width(backLabel) + 12
    drawInteractiveChamferButton(
        g = g,
        id = "topo.back",
        label = backLabel,
        x = breadLeft,
        y = breadY,
        w = backW,
        h = breadH,
        mouseX = mouseX,
        mouseY = mouseY,
        primary = false,
        accentHighlight = canBack,
        enabled = canBack
    ) {
        if (viewModel.navigateBack()) {
            graphCamera.snapReset()
            motion.triggerSubViewTransition(direction = -1)
        }
    }
    breadLeft += backW + 6

    var breadRight = x + w
    val curViewMode = viewModel.topologyViewMode
    if (curViewMode == PanelTopologyViewMode.LIST_LEDGER) {
        val searchW = min(230, max(96, breadRight - breadLeft - 60))
        val searchX = breadRight - searchW
        PanelTheme.drawChamferedBox(
            g = g,
            x = searchX,
            y = breadY,
            w = searchW,
            h = breadH,
            chamferBottomRight = 4,
            fillColor = PanelTheme.PAPER_INPUT,
            outlineColor = if (searchInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
        )
        val query = viewModel.topologyFilterQuery
        val cursor = if (searchInputFocused && ((System.currentTimeMillis() / 500L) % 2L == 0L)) "|" else ""
        val shown = if (query.isEmpty() && !searchInputFocused) {
            ellipsize(tr("epiphy_surface2d.panel.eom.searchPlaceholder"), searchW - 12)
        } else {
            ellipsize(query + cursor, searchW - 12)
        }
        val txtCol = if (query.isEmpty() && !searchInputFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
        g.drawString(panelFont, shown, searchX + 6, breadY + 6, txtCol, false)
        registerHitRegion(EpiphyControlPanelScreen.HitRegion(searchX, breadY, searchW, breadH) { searchInputFocused = true })
        breadRight = searchX - 8
    } else if (curViewMode == PanelTopologyViewMode.FOCUSED_CHAIN) {
        val btnW = 20
        breadRight -= btnW
        drawInteractiveChamferButton(g, "topo.nextTgt", "▸", breadRight, breadY, btnW, breadH, mouseX, mouseY, primary = false) {
            viewModel.selectAdjacentTarget(1)
            motion.triggerSubViewTransition(direction = 1)
        }
        breadRight -= (btnW + 3)
        drawInteractiveChamferButton(g, "topo.prevTgt", "◂", breadRight, breadY, btnW, breadH, mouseX, mouseY, primary = false) {
            viewModel.selectAdjacentTarget(-1)
            motion.triggerSubViewTransition(direction = -1)
        }
        breadRight -= 8
    }

    val activeGraphPreview = if (curViewMode != PanelTopologyViewMode.LIST_LEDGER) viewModel.buildActiveTopologyGraph() else null
    if (activeGraphPreview != null && activeGraphPreview.interactiveCamera) {
        val hiddenCnt = graphCamera.hiddenCount()
        if (hiddenCnt > 0) {
            val resLabel = tr("epiphy_surface2d.panel.topo.restoreHiddenBtn", hiddenCnt)
            val resW = panelFont.width(resLabel) + 12
            breadRight -= resW
            drawInteractiveChamferButton(g, "topo.restoreHidden", resLabel, breadRight, breadY, resW, breadH, mouseX, mouseY, primary = true) {
                graphCamera.restoreHiddenNodes()
            }
            breadRight -= 6
        }
    }

    // 面包屑定位文本
    val modeTitle = when (curViewMode) {
        PanelTopologyViewMode.LIST_LEDGER -> tr("epiphy_surface2d.panel.topo.mode.list")
        PanelTopologyViewMode.GLOBAL_GRAPH -> tr("epiphy_surface2d.panel.topo.mode.global")
        PanelTopologyViewMode.FOCUSED_CHAIN -> tr("epiphy_surface2d.panel.topo.mode.chain")
        PanelTopologyViewMode.MOD_FOOTPRINT -> tr("epiphy_surface2d.panel.topo.mode.footprint")
    }
    val detailEntity = when (curViewMode) {
        PanelTopologyViewMode.FOCUSED_CHAIN -> viewModel.selectedTopologyTargetId?.removePrefix("panelMinecraft.").orEmpty()
        PanelTopologyViewMode.MOD_FOOTPRINT -> viewModel.selectedTopologyModId.orEmpty()
        else -> ""
    }
    val breadText = if (detailEntity.isNotEmpty()) "$modeTitle  ▸  $detailEntity" else modeTitle
    if (breadRight > breadLeft + 24) {
        g.drawString(panelFont, ellipsize(breadText, breadRight - breadLeft), breadLeft, breadY + 6, PanelTheme.TEXT_BODY, false)
    }

    // 3. 主体区：「全宽清单表」或「左侧阻尼可收起抽屉 + 边缘一体把手 + 右侧拓扑画布 + 统一规格可展开检视器」
    val bodyY = breadY + breadH + 5
    val bodyH = max(84, h - (bodyY - y))

    if (curViewMode == PanelTopologyViewMode.LIST_LEDGER) {
        renderTopologyLedgerTable(g, x, bodyY, w, bodyH, mouseX, mouseY)
        return h
    }

    // 左侧一体化可收起目标抽屉：展开时顶栏内置收起键，收起时化为左缘 16px 全高工业侧条（点击整条即可展开）
    val maxDrawerW = min(196, max(138, (w * 0.27f).roundToInt()))
    val drawerOpen = motion.currentTopoDrawerOpen()
    val collapsedStripW = 16
    val occupiedLeftW = collapsedStripW + ((maxDrawerW - collapsedStripW) * drawerOpen).roundToInt()
    val graphAreaX = x + occupiedLeftW + 5
    val graphAreaW = max(140, x + w - graphAreaX)

    if (drawerOpen > 0.06f) {
        val drawW = max(collapsedStripW, occupiedLeftW)
        scissorStack.pushRect(g, x, bodyY, drawW, bodyH)
        try {
            val slideOffset = drawW - maxDrawerW
            renderTopologySideDrawer(g, x + slideOffset, bodyY, maxDrawerW, bodyH, mouseX, mouseY)
        } finally {
            scissorStack.pop(g)
        }
    } else {
        val stripHovered = mouseX >= x && mouseX < x + collapsedStripW && mouseY >= bodyY && mouseY < bodyY + bodyH
        motion.computePassThroughWipe("topo.collapsedStrip", stripHovered, wipeSpanScratch)
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = bodyY,
            w = collapsedStripW,
            h = bodyH,
            bgColor = PanelTheme.PAPER_CARD,
            anchorColor = PanelTheme.ACCENT_ORANGE,
            anchorWidth = 10,
            chamferBottomRight = 3
        )
        if (wipeSpanScratch[1] - wipeSpanScratch[0] > 0.015f) {
            SmoothVectorRenderer.drawSmoothChamferedPassThroughWipe(
                g,
                x.toFloat(),
                (bodyY + 3).toFloat(),
                collapsedStripW.toFloat(),
                (bodyH - 4).toFloat(),
                3f,
                wipeSpanScratch[0],
                wipeSpanScratch[1],
                PanelTheme.ACCENT_ORANGE,
                PanelTheme.ACCENT_ORANGE,
                PanelTheme.withAlpha(PanelTheme.PAPER_CARD_SPECULAR, 0.38f)
            )
        }
        val midArrowCol = if (stripHovered) PanelTheme.TEXT_ON_DARK else PanelTheme.ACCENT_ORANGE
        g.drawString(panelFont, "▸", x + 5, bodyY + (bodyH - 8) / 2, midArrowCol, false)
        registerHitRegion(
            EpiphyControlPanelScreen.HitRegion(
                x,
                bodyY,
                collapsedStripW,
                bodyH,
                widgetId = "topo.collapsedStrip",
                tooltipKey = "epiphy_surface2d.panel.topo.drawerExpand"
            ) {
                topologyDrawerExpanded = true
            }
        )
    }

    if (activeGraphPreview != null) {
        val line1 = if (activeGraphPreview.inspectorPrimaryKey != null) {
            tr(activeGraphPreview.inspectorPrimaryKey!!, *activeGraphPreview.inspectorPrimaryArgs.toTypedArray())
        } else {
            activeGraphPreview.inspectorPrimaryRaw
        }
        val secondaryRaw = activeGraphPreview.inspectorSecondaryRaw
        val detailRows = activeGraphPreview.inspectorDetailRows
        val sigKey = "$line1||$secondaryRaw||${detailRows.size}"
        if (sigKey != lastInspectorSignature) {
            if (lastInspectorSignature.isNotEmpty()) {
                motion.triggerInspectorContentTransition()
            }
            lastInspectorSignature = sigKey
            inspectorScrollY = 0.0
            if (!inspectorPinnedOpen) {
                inspectorDetailExpanded = false
            }
        }

        val toggleCtrl = activeGraphPreview.inspectorToggle
        val actCtrl = activeGraphPreview.inspectorAction
        val pivots = activeGraphPreview.inspectorPivots

        var previewCtrlWidth = 10
        if (toggleCtrl != null) {
            previewCtrlWidth += 36 + panelFont.width(tr(toggleCtrl.labelKey)) + 16
        }
        if (actCtrl != null) {
            previewCtrlWidth += panelFont.width(tr(actCtrl.labelKey)) + 18
        }
        for (pv in pivots.take(2)) {
            val pLabel = tr(pv.labelKey, *pv.labelArgs.toTypedArray())
            previewCtrlWidth += min(124, panelFont.width(pLabel) + 14) + 6
        }

        val line1CompactMaxW = max(84, graphAreaW - previewCtrlWidth - 18)
        val sigCompactMaxW = max(96, graphAreaW - 88)
        val line1Overflows = panelFont.width(line1) > line1CompactMaxW
        val sigOverflows = panelFont.width(secondaryRaw) > sigCompactMaxW
        val anyNeedsExpand = detailRows.isNotEmpty() || line1Overflows || sigOverflows

        val wrapWidth = max(120, graphAreaW - 24)
        val expandedPrimaryLines = if (inspectorDetailExpanded && anyNeedsExpand) {
            panelFont.split(net.minecraft.network.chat.Component.literal(line1), wrapWidth)
        } else {
            emptyList()
        }
        val expandedSecondaryLines = if (inspectorDetailExpanded && anyNeedsExpand && detailRows.isEmpty() && secondaryRaw.isNotBlank()) {
            panelFont.split(net.minecraft.network.chat.Component.literal(secondaryRaw), wrapWidth)
        } else {
            emptyList()
        }

        val detailContentTotalH = if (detailRows.isNotEmpty()) {
            expandedPrimaryLines.size * 11 + 4 + detailRows.size * 22
        } else {
            expandedPrimaryLines.size * 11 + expandedSecondaryLines.size * 11
        }

        val maxAllowedInspH = min(168, max(54, bodyH - 74))
        val desiredInspH = if (inspectorDetailExpanded && anyNeedsExpand) {
            min(maxAllowedInspH, max(76, 34 + detailContentTotalH + 8))
        } else {
            50
        }
        targetInspectorHeightPx = desiredInspH.toDouble()
        val inspectorH = motion.currentInspectorHeightPx(desiredInspH.toFloat()).roundToInt().coerceIn(48, maxAllowedInspH)
        val canvasH = max(58, bodyH - inspectorH - 6)

        cachedGraphCanvasBounds[0] = graphAreaX
        cachedGraphCanvasBounds[1] = bodyY
        cachedGraphCanvasBounds[2] = graphAreaW
        cachedGraphCanvasBounds[3] = canvasH
        activeGraphSupportsCamera = activeGraphPreview.interactiveCamera

        cachedGraphTargets.clear()
        val focusTopo = motion.focusHighlightAmount("topology.canvas")
        val subSlideX = motion.currentSubViewSlideX().roundToInt()
        val subReveal = motion.currentSubViewReveal().coerceIn(0.22f, 1f)
        val applySubFade = subReveal < 0.995f
        scissorStack.pushRect(g, graphAreaX, bodyY, graphAreaW, canvasH)
        if (applySubFade) {
            g.flush()
            RenderSystem.setShaderColor(1f, 1f, 1f, currentShellAlpha * subReveal)
        }
        try {
            TopologyGraphRenderer.renderGraphView(
                g = g,
                font = panelFont,
                x = graphAreaX + subSlideX,
                y = bodyY,
                w = graphAreaW,
                h = canvasH,
                mouseX = mouseX,
                mouseY = mouseY,
                graph = activeGraphPreview,
                motion = motion,
                camera = if (activeGraphPreview.interactiveCamera) graphCamera else null,
                onSelectNode = { nodeId -> viewModel.selectTopologyNode(nodeId) },
                onActionFeedback = { fb ->
                    viewModel.refreshTopologyProviders()
                    viewModel.postFeedback(fb)
                },
                outTargets = cachedGraphTargets
            )

            // 画布右上角内嵌式缩放与帮助芯片组：[?]  [−] [100%] [+] [适应]（状态显示与动作解耦）
            renderCanvasHeaderOverlayControls(
                g = g,
                canvasX = graphAreaX + subSlideX,
                canvasY = bodyY,
                canvasW = graphAreaW,
                interactiveCamera = activeGraphPreview.interactiveCamera,
                mouseX = mouseX,
                mouseY = mouseY
            )

            if (focusTopo > 0.05f) {
                SmoothVectorRenderer.drawSmoothChamferedOutline(
                    g,
                    graphAreaX.toFloat(),
                    bodyY.toFloat(),
                    graphAreaW.toFloat(),
                    canvasH.toFloat(),
                    0f,
                    6f,
                    1.4f,
                    PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, focusTopo)
                )
            }
            for (gt in cachedGraphTargets) {
                registerHitRegion(
                    EpiphyControlPanelScreen.HitRegion(gt.x, gt.y, gt.w, gt.h, rawTooltipText = gt.rawTooltip) {
                        val nowMs = System.currentTimeMillis()
                        if (gt.doubleClickPivot != null && lastClickedNodeId == gt.nodeId && (nowMs - lastClickedNodeMs) <= 380L) {
                            lastClickedNodeId = null
                            navigateToTopologyPivot(gt.doubleClickPivot)
                        } else {
                            lastClickedNodeId = gt.nodeId
                            lastClickedNodeMs = nowMs
                            gt.onClick()
                        }
                    }
                )
            }
        } finally {
            if (applySubFade) {
                g.flush()
                RenderSystem.setShaderColor(1f, 1f, 1f, currentShellAlpha)
            }
            scissorStack.pop(g)
        }

        // 底部平滑高度过渡检视器（支持完整滚轮浏览、方法级注入点 & 同方法 EOM 并列对照、固定展开开关）
        val inspY = bodyY + canvasH + 6
        PanelTheme.drawEditorialSheet(
            g = g,
            x = graphAreaX,
            y = inspY,
            w = graphAreaW,
            h = inspectorH,
            anchorColor = PanelTheme.INK_CONSOLE
        )

        val inspReveal = motion.currentInspectorContentReveal()
        val inspLiftY = ((1f - inspReveal) * 3f).roundToInt()
        val ctrlRowY = inspY + 6
        var ctrlRightEdge = graphAreaX + graphAreaW - 8

        if (inspectorDetailExpanded && anyNeedsExpand) {
            val collapseLabel = tr("epiphy_surface2d.panel.topo.collapseDetail")
            val collapseW = panelFont.width(collapseLabel) + 10
            ctrlRightEdge -= collapseW
            drawInteractiveChamferButton(
                g = g,
                id = "insp.collapseSig",
                label = collapseLabel,
                x = ctrlRightEdge,
                y = ctrlRowY,
                w = collapseW,
                h = 17,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = true
            ) {
                inspectorDetailExpanded = false
                inspectorPinnedOpen = false
            }
            ctrlRightEdge -= 4

            val pinLabel = tr(
                if (inspectorPinnedOpen) "epiphy_surface2d.panel.topo.unpinExpandBtn" else "epiphy_surface2d.panel.topo.pinExpandBtn"
            )
            val pinW = panelFont.width(pinLabel) + 10
            ctrlRightEdge -= pinW
            drawInteractiveChamferButton(
                g = g,
                id = "insp.pinOpen",
                label = pinLabel,
                x = ctrlRightEdge,
                y = ctrlRowY,
                w = pinW,
                h = 17,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = false,
                accentHighlight = inspectorPinnedOpen
            ) {
                inspectorPinnedOpen = !inspectorPinnedOpen
            }
            ctrlRightEdge -= 4

            val copyLabel = tr("epiphy_surface2d.panel.topo.copySignature")
            val copyW = panelFont.width(copyLabel) + 10
            ctrlRightEdge -= copyW
            drawInteractiveChamferButton(
                g = g,
                id = "insp.copySig",
                label = copyLabel,
                x = ctrlRightEdge,
                y = ctrlRowY,
                w = copyW,
                h = 17,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = false
            ) {
                val fullDump = buildString {
                    append(line1)
                    if (secondaryRaw.isNotBlank()) append('\n').append(secondaryRaw)
                    for (dr in detailRows) {
                        val badge = dr.badgeKey?.let { tr(it, *dr.badgeArgs.toTypedArray()) } ?: dr.badgeText
                        val secondary = dr.secondaryKey?.let { tr(it, *dr.secondaryArgs.toTypedArray()) } ?: dr.secondaryText
                        append('\n').append('[').append(badge).append("] ")
                            .append(dr.copyPayload.ifBlank { "${dr.primaryText} ($secondary)" })
                    }
                }
                Minecraft.getInstance().keyboardHandler.clipboard = fullDump
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.signatureCopied")
            }
            ctrlRightEdge -= 5
        }

        if (toggleCtrl != null) {
            val swW = 36
            val swX = ctrlRightEdge - swW
            val swY = ctrlRowY + 1
            val swLabel = tr(toggleCtrl.labelKey)
            val swLabelW = panelFont.width(swLabel)
            g.drawString(panelFont, swLabel, swX - swLabelW - 5, swY + 4, PanelTheme.TEXT_BODY, false)
            renderAnimatedRectToggle(
                g = g,
                controlId = toggleCtrl.controlId,
                x = swX,
                y = swY,
                w = swW,
                h = 15,
                value = toggleCtrl.active,
                enabled = !viewModel.isReadOnlyLocked,
                mouseX = mouseX,
                mouseY = mouseY
            ) {
                val fb = toggleCtrl.onToggle()
                viewModel.refreshTopologyProviders()
                viewModel.postFeedback(fb)
            }
            ctrlRightEdge = swX - swLabelW - 10
        }

        if (actCtrl != null) {
            val topoActKey = "topo.${actCtrl.actionId}"
            val pendingTopo = viewModel.pendingDangerousAction?.takeIf { it.actionId == topoActKey }
            if (pendingTopo != null) {
                val abortLabel = tr("epiphy_surface2d.panel.confirm.abortBtn")
                val confirmLabel = tr("epiphy_surface2d.panel.confirm.proceedBtn")
                val abortW = panelFont.width(abortLabel) + 10
                val confirmW = panelFont.width(confirmLabel) + 12
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.act.abort.${actCtrl.actionId}",
                    label = abortLabel,
                    x = ctrlRightEdge - abortW,
                    y = ctrlRowY,
                    w = abortW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = false
                ) {
                    viewModel.cancelDangerousConfirmation()
                }
                ctrlRightEdge -= (abortW + 4)
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.act.confirm.${actCtrl.actionId}",
                    label = confirmLabel,
                    x = ctrlRightEdge - confirmW,
                    y = ctrlRowY,
                    w = confirmW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = true,
                    dangerStyle = true,
                    enabled = !viewModel.isReadOnlyLocked
                ) {
                    viewModel.triggerOrConfirmAction(topoActKey, actCtrl.dangerous, actCtrl.confirmPromptSupplier) {
                        val fb = actCtrl.onInvoke()
                        viewModel.refreshTopologyProviders()
                        fb
                    }
                }
                ctrlRightEdge -= (confirmW + 5)
            } else {
                val rstLabel = tr(actCtrl.labelKey)
                val rstW = panelFont.width(rstLabel) + 12
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.act.${actCtrl.actionId}",
                    label = rstLabel,
                    x = ctrlRightEdge - rstW,
                    y = ctrlRowY,
                    w = rstW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = false,
                    dangerStyle = actCtrl.dangerous,
                    enabled = !viewModel.isReadOnlyLocked,
                    tooltipKey = actCtrl.tooltipKey
                ) {
                    viewModel.triggerOrConfirmAction(topoActKey, actCtrl.dangerous, actCtrl.confirmPromptSupplier) {
                        val fb = actCtrl.onInvoke()
                        viewModel.refreshTopologyProviders()
                        fb
                    }
                }
                ctrlRightEdge -= (rstW + 5)
            }
        }

        for ((pIdx, pv) in pivots.take(2).withIndex()) {
            val pLabel = tr(pv.labelKey, *pv.labelArgs.toTypedArray())
            val pW = min(122, panelFont.width(pLabel) + 12)
            if (ctrlRightEdge - pW < graphAreaX + 86) break
            drawInteractiveChamferButton(
                g = g,
                id = "insp.pv.slot$pIdx",
                label = ellipsize(pLabel, pW - 8),
                x = ctrlRightEdge - pW,
                y = ctrlRowY,
                w = pW,
                h = 17,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = pIdx == 0,
                accentHighlight = false
            ) {
                navigateToTopologyPivot(pv)
            }
            ctrlRightEdge -= (pW + 5)
        }

        val mainInkCol = PanelTheme.withAlpha(PanelTheme.TEXT_INK, inspReveal)
        val subCapCol = PanelTheme.withAlpha(PanelTheme.TEXT_CAPTION, inspReveal)

        if (inspectorDetailExpanded && anyNeedsExpand && inspectorH >= 64) {
            g.drawString(
                panelFont,
                ellipsize(tr("epiphy_surface2d.panel.topo.detailHeader"), max(50, ctrlRightEdge - graphAreaX - 14)),
                graphAreaX + 10,
                inspY + 10,
                subCapCol,
                false
            )
            g.fill(graphAreaX + 8, inspY + 25, graphAreaX + graphAreaW - 8, inspY + 26, PanelTheme.LINE_HAIRLINE)

            val scrollTop = inspY + 28
            val scrollH = max(18, inspectorH - 32)
            cachedInspectorScrollBounds[0] = graphAreaX + 4
            cachedInspectorScrollBounds[1] = scrollTop
            cachedInspectorScrollBounds[2] = graphAreaW - 8
            cachedInspectorScrollBounds[3] = scrollH

            inspectorMaxScrollY = max(0, detailContentTotalH - scrollH + 6).toDouble()
            inspectorScrollY = inspectorScrollY.coerceIn(0.0, inspectorMaxScrollY)
            val scrY = inspectorScrollY.roundToInt()

            scissorStack.pushRect(g, graphAreaX + 6, scrollTop, max(20, graphAreaW - 12), scrollH)
            try {
                var ly = scrollTop - scrY + inspLiftY
                for (seq in expandedPrimaryLines) {
                    if (ly + 10 >= scrollTop && ly <= scrollTop + scrollH) {
                        g.drawString(panelFont, seq, graphAreaX + 10, ly, mainInkCol, false)
                    }
                    ly += 11
                }
                if (detailRows.isNotEmpty()) {
                    ly += 3
                    val rowAvailW = graphAreaW - 24
                    for ((rIdx, dr) in detailRows.withIndex()) {
                        val badge = dr.badgeKey?.let { tr(it, *dr.badgeArgs.toTypedArray()) } ?: dr.badgeText
                        val secondary = dr.secondaryKey?.let { tr(it, *dr.secondaryArgs.toTypedArray()) } ?: dr.secondaryText
                        val drH = 21
                        if (ly + drH >= scrollTop && ly <= scrollTop + scrollH) {
                            val rHover = mouseX >= graphAreaX + 8 && mouseX < graphAreaX + graphAreaW - 12 &&
                                mouseY >= max(scrollTop, ly) && mouseY < min(scrollTop + scrollH, ly + drH)
                            val rSnap = motion.widgetSnapHover("insp.dr.$rIdx", rHover)
                            val rBg = if (rSnap > 0.02f) {
                                PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, rSnap * 0.65f)
                            } else {
                                PanelTheme.PAPER_CARD
                            }
                            g.fill(graphAreaX + 8, ly, graphAreaX + graphAreaW - 12, ly + drH - 1, rBg)
                            val rShift = drawSnapDropBar(
                                g = g,
                                barX = graphAreaX + 8,
                                barY = ly + 1,
                                barMaxH = drH - 3,
                                snapProgress = rSnap,
                                selected = dr.highlighted,
                                hoverColor = PanelTheme.ACCENT_ORANGE,
                                maxShiftPx = 3f
                            )
                            val badgeBg = when {
                                dr.highlighted -> PanelTheme.ACCENT_ORANGE
                                dr.tone == PanelMetricTone.FAULT_CRIMSON -> PanelTheme.STATE_DANGER
                                else -> PanelTheme.INK_CONSOLE
                            }
                            val badgeW = PanelTheme.drawNumberTag(
                                g = g,
                                font = panelFont,
                                label = badge,
                                x = graphAreaX + 13 + rShift,
                                y = ly + 4,
                                bgColor = badgeBg,
                                fgColor = PanelTheme.TEXT_ON_DARK
                            )
                            val textStartX = graphAreaX + 13 + rShift + badgeW + 6
                            val textMaxW = max(40, rowAvailW - badgeW - 16 - rShift)
                            g.drawString(panelFont, ellipsize(dr.primaryText, textMaxW), textStartX, ly + 2, mainInkCol, false)
                            if (secondary.isNotEmpty()) {
                                g.drawString(panelFont, ellipsize(secondary, textMaxW), textStartX, ly + 12, subCapCol, false)
                            }
                            g.fill(graphAreaX + 10, ly + drH - 1, graphAreaX + graphAreaW - 14, ly + drH, PanelTheme.LINE_HAIRLINE)

                            val copyStr = dr.copyPayload.ifBlank { "$badge ${dr.primaryText} ($secondary)" }
                            registerHitRegion(
                                EpiphyControlPanelScreen.HitRegion(graphAreaX + 8, ly, rowAvailW, drH - 1, rawTooltipText = "${dr.primaryText}\n$secondary") {
                                    Minecraft.getInstance().keyboardHandler.clipboard = copyStr
                                    viewModel.postToast(true, "epiphy_surface2d.panel.toast.signatureCopied")
                                }
                            )
                        }
                        ly += drH + 1
                    }
                } else {
                    for (seq in expandedSecondaryLines) {
                        if (ly + 10 >= scrollTop && ly <= scrollTop + scrollH) {
                            g.drawString(panelFont, seq, graphAreaX + 10, ly, subCapCol, false)
                        }
                        ly += 11
                    }
                }

                // 检视器右侧细滚动进度条
                if (inspectorMaxScrollY > 2.0) {
                    val sbX = graphAreaX + graphAreaW - 7
                    g.fill(sbX, scrollTop, sbX + 2, scrollTop + scrollH, PanelTheme.LINE_CARD_BORDER)
                    val thumbH = max(12, (scrollH * (scrollH.toDouble() / max(1, detailContentTotalH))).roundToInt()).coerceAtMost(scrollH)
                    val ratio = (inspectorScrollY / inspectorMaxScrollY).coerceIn(0.0, 1.0)
                    val thumbY = scrollTop + ((scrollH - thumbH) * ratio).roundToInt()
                    g.fill(sbX, thumbY, sbX + 2, thumbY + thumbH, PanelTheme.ACCENT_ORANGE)
                }
            } finally {
                scissorStack.pop(g)
            }
        } else {
            val line1MaxW = max(80, ctrlRightEdge - (graphAreaX + 14))
            g.drawString(panelFont, ellipsize(line1, line1MaxW), graphAreaX + 10, inspY + 10 + inspLiftY, mainInkCol, false)
            if (anyNeedsExpand) {
                registerHitRegion(
                    EpiphyControlPanelScreen.HitRegion(graphAreaX + 10, inspY + 6, line1MaxW, 15, rawTooltipText = line1) {
                        inspectorDetailExpanded = true
                    }
                )
            }

            val compactLine2 = if (detailRows.isNotEmpty()) {
                val firstRow = detailRows.first()
                val badge = firstRow.badgeKey?.let { tr(it, *firstRow.badgeArgs.toTypedArray()) } ?: firstRow.badgeText
                val extra = if (detailRows.size > 1) "  [+${detailRows.size - 1}]" else ""
                "$badge ${firstRow.primaryText}$extra"
            } else {
                secondaryRaw
            }

            if (anyNeedsExpand) {
                val expLabel = tr("epiphy_surface2d.panel.topo.expandDetail")
                val expW = panelFont.width(expLabel) + 12
                val expX = graphAreaX + graphAreaW - expW - 8
                val expY = inspY + 27
                val sigMaxW = max(60, expX - (graphAreaX + 16))
                g.drawString(panelFont, ellipsize(compactLine2, sigMaxW), graphAreaX + 10, inspY + 30 + inspLiftY, subCapCol, false)
                registerHitRegion(
                    EpiphyControlPanelScreen.HitRegion(graphAreaX + 10, inspY + 26, sigMaxW, 16, rawTooltipText = "$line1\n$compactLine2") {
                        inspectorDetailExpanded = true
                    }
                )
                drawInteractiveChamferButton(
                    g = g,
                    id = "insp.expandSig",
                    label = expLabel,
                    x = expX,
                    y = expY,
                    w = expW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = false
                ) {
                    inspectorDetailExpanded = true
                }
            } else {
                val sigFullW = max(80, graphAreaW - 20)
                g.drawString(panelFont, compactLine2, graphAreaX + 10, inspY + 30 + inspLiftY, subCapCol, false)
                if (compactLine2.isNotBlank()) {
                    registerHitRegion(EpiphyControlPanelScreen.HitRegion(graphAreaX + 10, inspY + 26, sigFullW, 15, rawTooltipText = compactLine2) {})
                }
            }
        }
    } else {
        targetInspectorHeightPx = 50.0
        PanelTheme.drawEditorialSheet(g, graphAreaX, bodyY, graphAreaW, bodyH)
        g.drawString(
            panelFont,
            tr("epiphy_surface2d.panel.eom.emptyTargets"),
            graphAreaX + 14,
            bodyY + 20,
            PanelTheme.TEXT_CAPTION,
            false
        )
    }

    return h
}

private fun EpiphyControlPanelScreen.renderCanvasHeaderOverlayControls(
    g: GuiGraphics,
    canvasX: Int,
    canvasY: Int,
    canvasW: Int,
    interactiveCamera: Boolean,
    mouseX: Int,
    mouseY: Int
) {
    if (canvasW < 180) return
    var rx = canvasX + canvasW - 6
    val cy = canvasY + 3
    val ch = 15

    // [?] 悬停操作指南芯片
    rx -= 15
    drawInteractiveChamferButton(
        g = g,
        id = "canvas.helpChip",
        label = "?",
        x = rx,
        y = cy,
        w = 15,
        h = ch,
        mouseX = mouseX,
        mouseY = mouseY,
        primary = false,
        tooltipKey = "epiphy_surface2d.panel.topo.canvasHelpTip"
    ) {}
    rx -= 4

    if (!interactiveCamera) return

    // [适应] 按钮（触发真实包围盒居中适配）
    val fitTxt = tr("epiphy_surface2d.panel.topo.fitShortBtn")
    val fitW = panelFont.width(fitTxt) + 10
    rx -= fitW
    drawInteractiveChamferButton(g, "canvas.fit", fitTxt, rx, cy, fitW, ch, mouseX, mouseY, primary = false) {
        graphCamera.fitToContent()
    }
    rx -= 3

    // [+] 放大
    rx -= 15
    drawInteractiveChamferButton(g, "canvas.zoomIn", "+", rx, cy, 15, ch, mouseX, mouseY, primary = false) {
        graphCamera.zoomAt(1.22f, canvasW * 0.5f, 110f)
    }
    rx -= 2

    // 独立百分比状态标签（纯读数，不与按钮混杂）
    val pctStr = "${(graphCamera.zoom * 100f).roundToInt()}%"
    val pctW = max(28, panelFont.width(pctStr) + 6)
    rx -= pctW
    PanelTheme.drawChamferedBox(g, rx, cy, pctW, ch, chamferBottomRight = 2, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
    g.drawString(panelFont, pctStr, rx + (pctW - panelFont.width(pctStr)) / 2, cy + 4, PanelTheme.ACCENT_ORANGE, false)
    rx -= 2

    // [−] 缩小
    rx -= 15
    drawInteractiveChamferButton(g, "canvas.zoomOut", "-", rx, cy, 15, ch, mouseX, mouseY, primary = false) {
        graphCamera.zoomAt(1f / 1.22f, canvasW * 0.5f, 110f)
    }
}

/**
 * 拓扑图模式下位于左侧的一体化可收起工业目标抽屉：
 * - 顶栏整合计数与 `[◂]` 收起键；
 * - 列表行接入 200ms Snap 浅蓝色条自顶向下落下 + 整行右移，并在行尾提供 `[+]` 将目标钉入当前画布。
 */
private fun EpiphyControlPanelScreen.renderTopologySideDrawer(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    mouseX: Int,
    mouseY: Int
) {
    cachedTopologyListBounds[0] = x
    cachedTopologyListBounds[1] = y
    cachedTopologyListBounds[2] = w
    cachedTopologyListBounds[3] = h

    PanelTheme.drawEditorialSheet(
        g = g,
        x = x,
        y = y,
        w = w,
        h = h,
        bgColor = PanelTheme.PAPER_CARD,
        anchorColor = PanelTheme.ACCENT_ORANGE,
        anchorWidth = min(28, w - 10)
    )

    val targets = viewModel.filteredTopologyTargets()
    scissorStack.pushRect(g, x + 2, y + 4, max(4, w - 4), max(4, h - 8))
    try {
        // 抽屉一体化顶栏：目标计数 + 右侧 [◂] 收起按钮
        val hdrY = y + 6
        val hdrTitle = tr("epiphy_surface2d.panel.topo.drawerTitle", targets.size)
        g.drawString(panelFont, ellipsize(hdrTitle, w - 30), x + 7, hdrY + 3, PanelTheme.TEXT_CAPTION, false)
        drawInteractiveChamferButton(
            g = g,
            id = "topo.drawerCollapseBtn",
            label = "◂",
            x = x + w - 21,
            y = hdrY,
            w = 15,
            h = 14,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            tooltipKey = "epiphy_surface2d.panel.topo.drawerCollapse"
        ) {
            topologyDrawerExpanded = false
        }

        // 紧凑搜索框
        val searchX = x + 6
        val searchY = hdrY + 16
        val searchW = max(24, w - 12)
        val searchH = 15
        PanelTheme.drawChamferedBox(
            g = g,
            x = searchX,
            y = searchY,
            w = searchW,
            h = searchH,
            chamferBottomRight = 3,
            fillColor = PanelTheme.PAPER_INPUT,
            outlineColor = if (searchInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
        )
        val query = viewModel.topologyFilterQuery
        val cursor = if (searchInputFocused && ((System.currentTimeMillis() / 500L) % 2L == 0L)) "|" else ""
        val shown = if (query.isEmpty() && !searchInputFocused) {
            ellipsize(tr("epiphy_surface2d.panel.eom.searchPlaceholder"), searchW - 8)
        } else {
            ellipsize(query + cursor, searchW - 8)
        }
        val txtCol = if (query.isEmpty() && !searchInputFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
        g.drawString(panelFont, shown, searchX + 4, searchY + 4, txtCol, false)
        registerHitRegion(EpiphyControlPanelScreen.HitRegion(searchX, searchY, searchW, searchH) { searchInputFocused = true })

        val listTop = searchY + searchH + 4
        val listH = max(12, y + h - listTop - 4)
        val rowH = 26
        val totalH = targets.size * rowH
        topologyListMaxScroll = max(0, totalH - listH).toDouble()
        topologyListScrollY = topologyListScrollY.coerceIn(0.0, topologyListMaxScroll)

        scissorStack.pushRect(g, x + 3, listTop, max(4, w - 6), listH)
        try {
            if (targets.isEmpty()) {
                g.drawString(
                    panelFont,
                    ellipsize(tr("epiphy_surface2d.panel.eom.emptyTargets"), w - 16),
                    x + 8,
                    listTop + 8,
                    PanelTheme.TEXT_CAPTION,
                    false
                )
            } else {
                val offset = topologyListScrollY.roundToInt()
                val firstRow = (offset / rowH).coerceAtMost(targets.size)
                val lastRow = ((offset + listH) / rowH + 1).coerceAtMost(targets.size)
                var ry = listTop - offset + firstRow * rowH
                for (index in firstRow until lastRow) {
                    val entry = targets[index]
                    if (ry + rowH >= listTop && ry <= listTop + listH) {
                        val selected = entry.targetId == viewModel.selectedTopologyTargetId
                        val hovered = mouseX >= x + 4 && mouseX < x + w - 4 &&
                            mouseY >= max(listTop, ry) && mouseY < min(listTop + listH, ry + rowH - 1)
                        val snapHv = motion.widgetSnapHover("drw.row.$index", hovered)
                        val rowBg = when {
                            selected -> PanelTheme.PAPER_SUBPANEL
                            snapHv > 0.02f -> PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, snapHv * 0.55f)
                            else -> PanelTheme.PAPER_CARD
                        }
                        g.fill(x + 4, ry, x + w - 4, ry + rowH - 1, rowBg)
                        val shiftX = drawSnapDropBar(
                            g = g,
                            barX = x + 4,
                            barY = ry + 1,
                            barMaxH = rowH - 2,
                            snapProgress = snapHv,
                            selected = selected,
                            hoverColor = PanelTheme.ACCENT_ORANGE,
                            maxShiftPx = 4f
                        )
                        g.fill(x + 6, ry + rowH - 1, x + w - 6, ry + rowH, PanelTheme.LINE_HAIRLINE)

                        val reservePinW = if (hovered && activeGraphSupportsCamera) 18 else 0
                        PanelTheme.drawStatusDot(g, (x + 11 + shiftX).toFloat(), (ry + 8).toFloat(), 2.1f, PanelTheme.toneColor(entry.statusTone))
                        val titleStr = entry.titleKey?.let { tr(it) } ?: entry.fallbackTitle
                        g.drawString(
                            panelFont,
                            ellipsize(titleStr, w - 24 - shiftX - reservePinW),
                            x + 17 + shiftX,
                            ry + 4,
                            if (selected) PanelTheme.TEXT_INK else PanelTheme.TEXT_BODY,
                            false
                        )
                        val subStr = entry.ownerModLabel.ifBlank { entry.subtitle }
                        g.drawString(
                            panelFont,
                            ellipsize(subStr, w - 24 - shiftX - reservePinW),
                            x + 17 + shiftX,
                            ry + 14,
                            PanelTheme.TEXT_MUTED,
                            false
                        )

                        val tid = entry.targetId
                        if (hovered && activeGraphSupportsCamera) {
                            val pinX = x + w - 19
                            val pinY = ry + 6
                            drawInteractiveChamferButton(
                                g = g,
                                id = "drw.pin.$index",
                                label = "+",
                                x = pinX,
                                y = pinY,
                                w = 13,
                                h = 13,
                                mouseX = mouseX,
                                mouseY = mouseY,
                                primary = false,
                                tooltipKey = "epiphy_surface2d.panel.topo.pinIntoGraphTip"
                            ) {
                                val graphNow = viewModel.buildActiveTopologyGraph()
                                val matchedTargetNode = graphNow?.nodes?.firstOrNull { n ->
                                    n.nodeId == tid || n.nodeId.endsWith(":$tid") || n.rawTooltip == tid
                                }?.nodeId
                                val matchedOwnerNode = if (entry.ownerModId.isNotBlank()) {
                                    val oid = entry.ownerModId
                                    graphNow?.nodes?.firstOrNull { n ->
                                        n.nodeId == oid || n.nodeId.endsWith(":$oid")
                                    }?.nodeId
                                } else {
                                    null
                                }
                                graphCamera.pinNodes(listOfNotNull(matchedTargetNode ?: tid, matchedOwnerNode))
                                viewModel.selectTopologyTarget(tid)
                                if (matchedTargetNode != null) {
                                    viewModel.selectTopologyNode(matchedTargetNode)
                                }
                                motion.triggerGuidedFocus("topology.canvas")
                            }
                        }

                        registerHitRegion(EpiphyControlPanelScreen.HitRegion(x + 4, ry, w - 8 - reservePinW, rowH - 1, rawTooltipText = tid) {
                            val nowMs = System.currentTimeMillis()
                            val isDoubleClick = (lastClickedDrawerTargetId == tid) && (nowMs - lastClickedDrawerMs <= 380L)
                            lastClickedDrawerTargetId = tid
                            lastClickedDrawerMs = nowMs

                            if (isDoubleClick && viewModel.topologyViewMode != PanelTopologyViewMode.FOCUSED_CHAIN) {
                                lastClickedDrawerTargetId = null
                                viewModel.openFocusedTarget(tid)
                                graphCamera.snapReset()
                                motion.triggerSubViewTransition(direction = 1)
                            } else {
                                // 单击左侧目标清单保持当前视图模式不变：在整体结构/Mod足迹中定位高亮并居中聚焦，在单点链中切换目标
                                viewModel.selectTopologyTarget(tid)
                                if (viewModel.topologyViewMode == PanelTopologyViewMode.FOCUSED_CHAIN) {
                                    graphCamera.snapReset()
                                    motion.triggerSubViewTransition(direction = 1)
                                } else {
                                    val graphNow = viewModel.buildActiveTopologyGraph()
                                    val matchedNodeId = graphNow?.nodes?.firstOrNull { n ->
                                        n.nodeId == tid || n.nodeId.endsWith(":$tid") || n.rawTooltip == tid
                                    }?.nodeId
                                    if (matchedNodeId != null) {
                                        viewModel.selectTopologyNode(matchedNodeId)
                                        graphCamera.requestFocusNode(matchedNodeId)
                                    } else {
                                        graphCamera.requestFocusNode(tid)
                                    }
                                    motion.triggerGuidedFocus("topology.canvas")
                                }
                            }
                        })
                    }
                    ry += rowH
                }
            }
        } finally {
            scissorStack.pop(g)
        }
    } finally {
        scissorStack.pop(g)
    }
}

private fun EpiphyControlPanelScreen.renderTopologyLedgerTable(
    g: GuiGraphics,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    mouseX: Int,
    mouseY: Int
) {
    cachedTopologyListBounds[0] = x
    cachedTopologyListBounds[1] = y
    cachedTopologyListBounds[2] = w
    cachedTopologyListBounds[3] = h
    PanelTheme.drawEditorialSheet(g, x, y, w, h, anchorWidth = 36)

    // 全宽表头栏
    val headerH = 18
    val colTargetX = x + 16
    val colSourceX = x + (w * 0.44f).roundToInt()
    val colSlotX = x + (w * 0.64f).roundToInt()
    val colActX = x + w - 108

    g.fill(x + 2, y + 4, x + w - 2, y + 4 + headerH, PanelTheme.PAPER_SUBPANEL)
    g.drawString(panelFont, tr("epiphy_surface2d.panel.topo.colTarget"), colTargetX, y + 9, PanelTheme.TEXT_CAPTION, false)
    g.drawString(panelFont, tr("epiphy_surface2d.panel.topo.colSource"), colSourceX, y + 9, PanelTheme.TEXT_CAPTION, false)
    g.drawString(panelFont, tr("epiphy_surface2d.panel.topo.colSlot"), colSlotX, y + 9, PanelTheme.TEXT_CAPTION, false)
    g.drawString(panelFont, tr("epiphy_surface2d.panel.topo.colAction"), colActX, y + 9, PanelTheme.TEXT_CAPTION, false)

    val targets = viewModel.filteredTopologyTargets()
    val listTop = y + 4 + headerH + 1
    val listH = max(24, h - headerH - 8)
    val rowH = 30
    topologyListMaxScroll = max(0, targets.size * rowH - listH).toDouble()
    clampScroll()
    val scrollInt = topologyListScrollY.roundToInt()

    scissorStack.pushRect(g, x + 2, listTop, w - 4, listH)
    try {
        if (targets.isEmpty()) {
            g.drawString(panelFont, tr("epiphy_surface2d.panel.eom.emptyTargets"), x + 14, listTop + 12, PanelTheme.TEXT_CAPTION, false)
            return
        }
        val firstRow = (scrollInt / rowH - 2).coerceIn(0, targets.size)
        val lastRow = ((scrollInt + listH) / rowH + 3).coerceAtMost(targets.size)
        var ry = listTop - scrollInt + firstRow * rowH
        for (idx in firstRow until lastRow) {
            val entry = targets[idx]
            val drawRy = ry + motion.cardStaggerOffsetY(idx.coerceAtMost(5)).roundToInt()
            if (drawRy + rowH >= listTop && drawRy <= listTop + listH) {
                val isSel = entry.targetId == viewModel.selectedTopologyTargetId
                val inClipY = mouseY >= max(drawRy, listTop) && mouseY < min(drawRy + rowH, listTop + listH)
                val hovered = mouseX >= x && mouseX < x + w && inClipY
                val snapHv = motion.widgetSnapHover("ledger.row.$idx", hovered)

                val bg = when {
                    isSel -> PanelTheme.PAPER_SUBPANEL
                    snapHv > 0.02f -> PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, snapHv * 0.55f)
                    else -> PanelTheme.PAPER_CARD
                }
                g.fill(x + 2, drawRy, x + w - 2, drawRy + rowH - 1, bg)
                g.fill(x + 6, drawRy + rowH - 1, x + w - 6, drawRy + rowH, PanelTheme.LINE_HAIRLINE)
                val shiftX = drawSnapDropBar(
                    g = g,
                    barX = x + 2,
                    barY = drawRy + 2,
                    barMaxH = rowH - 4,
                    snapProgress = snapHv,
                    selected = isSel,
                    hoverColor = PanelTheme.ACCENT_ORANGE,
                    maxShiftPx = 4f
                )

                PanelTheme.drawStatusDot(g, (x + 10 + shiftX).toFloat(), (drawRy + 10).toFloat(), radius = 2.2f, color = PanelTheme.toneColor(entry.statusTone))
                val titleStr = if (entry.titleKey != null) tr(entry.titleKey!!) else entry.fallbackTitle
                g.drawString(panelFont, ellipsize(titleStr, colSourceX - colTargetX - 8 - shiftX), colTargetX + shiftX, drawRy + 5, PanelTheme.TEXT_INK, false)
                g.drawString(panelFont, ellipsize(entry.subtitle, colSourceX - colTargetX - 8 - shiftX), colTargetX + shiftX, drawRy + 17, PanelTheme.TEXT_CAPTION, false)

                // 来源模组列（可点击一键跳入 Mod 改动足迹）
                val modText = entry.ownerModLabel.ifBlank { entry.ownerModId }
                if (modText.isNotEmpty()) {
                    val modMaxW = colSlotX - colSourceX - 8
                    val modBtnW = min(modMaxW, panelFont.width(modText) + 10)
                    drawInteractiveChamferButton(
                        g = g,
                        id = "ledger.mod.${entry.targetId}",
                        label = ellipsize(modText, modBtnW - 6),
                        x = colSourceX,
                        y = drawRy + 6,
                        w = modBtnW,
                        h = 17,
                        mouseX = mouseX,
                        mouseY = mouseY,
                        primary = false,
                        tooltipKey = "epiphy_surface2d.panel.topo.openModBtn"
                    ) {
                        viewModel.openModFootprint(entry.ownerModId.ifBlank { modText })
                        graphCamera.snapReset()
                        motion.triggerSubViewTransition(direction = 1)
                    }
                }

                // 槽位 / 共存摘要列
                g.drawString(panelFont, ellipsize(entry.slotSummary.ifBlank { entry.badgeText }, colActX - colSlotX - 8), colSlotX, drawRy + 10, PanelTheme.TEXT_BODY, false)

                // 右侧快捷操作：可选行内 FastGate 开关 + [查看单链 ▸]
                var ax = x + w - 8
                val chainLabel = tr("epiphy_surface2d.panel.topo.openChainBtn")
                val chainW = panelFont.width(chainLabel) + 10
                ax -= chainW
                drawInteractiveChamferButton(
                    g = g,
                    id = "ledger.chain.${entry.targetId}",
                    label = chainLabel,
                    x = ax,
                    y = drawRy + 6,
                    w = chainW,
                    h = 17,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = true
                ) {
                    viewModel.openFocusedTarget(entry.targetId)
                    graphCamera.snapReset()
                    motion.triggerSubViewTransition(direction = 1)
                }

                val qt = entry.quickToggle
                if (qt != null) {
                    ax -= 42
                    renderAnimatedRectToggle(
                        g = g,
                        controlId = qt.controlId,
                        x = ax,
                        y = drawRy + 7,
                        w = 36,
                        h = 15,
                        value = qt.active,
                        enabled = !viewModel.isReadOnlyLocked,
                        mouseX = mouseX,
                        mouseY = mouseY
                    ) {
                        val fb = qt.onToggle()
                        viewModel.refreshTopologyProviders()
                        viewModel.postFeedback(fb)
                    }
                }

                // 整行空白区域点击也可选中目标
                registerHitRegion(
                    EpiphyControlPanelScreen.HitRegion(x + 2, drawRy, colSourceX - x - 4, rowH, rawTooltipText = entry.targetId) {
                        viewModel.selectTopologyTarget(entry.targetId)
                    }
                )
            }
            ry += rowH
        }
    } finally {
        scissorStack.pop(g)
    }
}

// =========================================================================
// 页签 4：调试遥测（左栏消费已注册 PanelDiagnosticsContributor，右栏承载本模块 2D 预览台）
// =========================================================================

