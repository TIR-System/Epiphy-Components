// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import dev.epiphy.api.panel.PanelTopologyPivotLink
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.resources.language.I18n
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 渲染热路径轻量本地化查询：直接走原版 `I18n.get` 字典查找，避免每帧构造大量 `MutableComponent` 引发周期性 Young GC。
 */
internal fun tr(key: String, vararg args: Any): String =
    try {
        if (args.isEmpty()) I18n.get(key) else I18n.get(key, *args)
    } catch (_: Throwable) {
        key
    }

/**
 * 面向交互式拓扑图的平滑二维相机（支持宽幅缩放 `[0.30f, 2.60f]`、自由平移、单节点独立拖拽偏移与临时隐藏/恢复节点）。
 *
 * 已知边界：
 * - 仅在 [PanelTopologyGraphView.interactiveCamera] 为 `true` 时生效；节点偏移与隐藏状态仅驻留当前会话内存。
 */
class GraphCamera2D {
    var panX: Float = 0f
        private set
    var panY: Float = 0f
        private set
    var zoom: Float = 1f
        private set

    private var targetPanX: Float = 0f
    private var targetPanY: Float = 0f
    private var targetZoom: Float = 1f

    private val nodeOffsets = HashMap<String, FloatArray>()
    private val hiddenNodes = HashSet<String>()

    fun step(dtSec: Float) {
        val alpha = (1.0 - exp((-dtSec * 14.0).toDouble())).toFloat().coerceIn(0.05f, 1f)
        panX += (targetPanX - panX) * alpha
        panY += (targetPanY - panY) * alpha
        zoom += (targetZoom - zoom) * alpha
    }

    fun panBy(dx: Float, dy: Float) {
        targetPanX = (targetPanX + dx).coerceIn(-2600f, 2600f)
        targetPanY = (targetPanY + dy).coerceIn(-2600f, 2600f)
    }

    fun zoomAt(factor: Float, cursorLocalX: Float, cursorLocalY: Float) {
        val prevZoom = targetZoom
        val nextZoom = (prevZoom * factor).coerceIn(0.30f, 2.60f)
        if (abs(nextZoom - prevZoom) < 1e-4f) return
        val ratio = nextZoom / prevZoom
        targetPanX = (cursorLocalX - (cursorLocalX - targetPanX) * ratio).coerceIn(-2600f, 2600f)
        targetPanY = (cursorLocalY - (cursorLocalY - targetPanY) * ratio).coerceIn(-2600f, 2600f)
        targetZoom = nextZoom
    }

    fun dragNodeBy(nodeId: String, dxScreen: Float, dyScreen: Float) {
        val z = zoom.coerceAtLeast(0.30f)
        val arr = nodeOffsets.computeIfAbsent(nodeId) { FloatArray(2) }
        arr[0] = (arr[0] + dxScreen / z).coerceIn(-2400f, 2400f)
        arr[1] = (arr[1] + dyScreen / z).coerceIn(-2400f, 2400f)
    }

    fun nodeOffsetX(nodeId: String): Float = nodeOffsets[nodeId]?.get(0) ?: 0f

    fun nodeOffsetY(nodeId: String): Float = nodeOffsets[nodeId]?.get(1) ?: 0f

    fun hasCustomNodeOffsets(): Boolean = nodeOffsets.isNotEmpty()

    fun hideNode(nodeId: String) {
        hiddenNodes.add(nodeId)
    }

    fun isNodeHidden(nodeId: String): Boolean = nodeId in hiddenNodes

    fun hiddenCount(): Int = hiddenNodes.size

    fun restoreHiddenNodes() {
        hiddenNodes.clear()
    }

    fun reset() {
        targetPanX = 0f
        targetPanY = 0f
        targetZoom = 1f
        nodeOffsets.clear()
        hiddenNodes.clear()
    }

    fun snapReset() {
        panX = 0f
        panY = 0f
        zoom = 1f
        targetPanX = 0f
        targetPanY = 0f
        targetZoom = 1f
        nodeOffsets.clear()
        hiddenNodes.clear()
    }
}

/**
 * 通用纯数据节点连线拓扑图绘制器（GUI 基座原语：仅消费 `:epiphy-api` 的 [PanelTopologyGraphView]，不感知具体业务模块）。
 *
 * 工作机制与已知边界：
 * 1. 按 `columnIndex` 与 `rowOrder` 自动计算自适应多列节点布局，支持 [GraphCamera2D] 平移缩放、悬停链路高亮、
 *    双点渐隐尾迹信号流脉冲以及双击枢轴下钻；
 * 2. 全部几何图元经 [SmoothVectorRenderer] 同批写入 `RenderType.gui()` 并在局部 `drawManaged` 内提交；
 * 3. 已知边界：单点聚焦链禁用手动缩放以维持全宽舒展阅读；整体全景图支持拖拽平移与滚轮缩放。
 */
object TopologyGraphRenderer {

    data class GraphClickTarget(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val nodeId: String,
        val rawTooltip: String?,
        val doubleClickPivot: PanelTopologyPivotLink?,
        val onClick: () -> Unit
    )

    private data class PlacedNodeBox(
        val node: PanelTopologyNode,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int
    ) {
        val leftPortX: Float get() = x.toFloat()
        val rightPortX: Float get() = (x + w).toFloat()
        val centerPortY: Float get() = (y + h * 0.5f)
        val centerX: Float get() = (x + w * 0.5f)
        val topY: Float get() = y.toFloat()
        val bottomY: Float get() = (y + h).toFloat()
    }

    fun renderGraphView(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int,
        graph: PanelTopologyGraphView,
        motion: PanelMotionController,
        camera: GraphCamera2D?,
        onSelectNode: (String) -> Unit,
        onActionFeedback: (PanelActionFeedback) -> Unit,
        outTargets: MutableList<GraphClickTarget>
    ) {
        drawBlueprintCanvas(g, font, x, y, w, h, tr(graph.canvasHeaderKey), motion.ageSeconds)
        if (w < 160 || h < 76 || graph.nodes.isEmpty()) return

        val useCam = graph.interactiveCamera && camera != null
        val camZoom = if (useCam) camera!!.zoom else 1f
        val camPanX = if (useCam) camera!!.panX else 0f
        val camPanY = if (useCam) camera!!.panY else 0f

        val innerX = x + 12
        val innerY = y + 22
        val innerW = w - 24
        val innerH = h - 28

        val numCols = graph.totalColumns.coerceIn(2, 5)
        val gapX = max(18, min(34, (innerW - numCols * 88) / max(1, numCols - 1)))
        val colW = ((innerW - gapX * (numCols - 1)) / numCols).coerceAtLeast(62)
        val centerY = innerY + innerH / 2

        val visibleNodesList = if (useCam) {
            graph.nodes.filter { !camera!!.isNodeHidden(it.nodeId) }
        } else {
            graph.nodes
        }

        val placedById = LinkedHashMap<String, PlacedNodeBox>(visibleNodesList.size * 2)
        val byCol = visibleNodesList.groupBy { it.columnIndex.coerceIn(0, numCols - 1) }

        var staggerIdx = 0
        for (colIdx in 0 until numCols) {
            val colNodes = byCol[colIdx].orEmpty().sortedBy { it.rowOrder }
            if (colNodes.isEmpty()) continue
            val worldColX = innerX + colIdx * (colW + gapX)
            val boxH = when {
                colNodes.size == 1 -> 46
                colNodes.size == 2 -> 40
                colNodes.size <= 4 -> 34
                else -> 28
            }
            val gapY = if (colNodes.size <= 3) 8 else 6
            val sh = if (useCam) max(22, (boxH * camZoom).roundToInt()) else boxH
            val sw = if (useCam) max(42, (colW * camZoom).roundToInt()) else colW
            val stepY = if (useCam) max(sh + 4, ((boxH + gapY) * camZoom).roundToInt()) else (boxH + gapY)
            val totalColH = colNodes.size * stepY - max(4, stepY - sh)
            val baseStartY = if (useCam) {
                (y + ((centerY - y) * camZoom + camPanY) - totalColH / 2f).roundToInt()
            } else {
                (centerY - totalColH / 2).coerceIn(innerY + 2, max(innerY + 2, y + h - totalColH - 4))
            }
            val baseColSx = if (useCam) (x + ((worldColX - x) * camZoom + camPanX)).roundToInt() else worldColX

            for ((rIdx, node) in colNodes.withIndex()) {
                val staggerY = motion.cardStaggerOffsetY(staggerIdx++).roundToInt()
                val dragDx = if (useCam) (camera!!.nodeOffsetX(node.nodeId) * camZoom).roundToInt() else 0
                val dragDy = if (useCam) (camera!!.nodeOffsetY(node.nodeId) * camZoom).roundToInt() else 0
                val sx = baseColSx + dragDx
                val sy = baseStartY + rIdx * stepY + staggerY + dragDy
                placedById[node.nodeId] = PlacedNodeBox(node, sx, sy, sw, sh)
            }
        }

        // 仅当光标位于画布有效内容区（避开顶部 21px 固定表头）时判定悬停节点
        val contentTop = y + 21
        val mouseInCanvas = mouseX >= x && mouseX < x + w && mouseY >= contentTop && mouseY < y + h
        var hoveredNodeId: String? = null
        if (mouseInCanvas) {
            for (placed in placedById.values) {
                if (mouseX >= placed.x && mouseX < placed.x + placed.w && mouseY >= placed.y && mouseY < placed.y + placed.h) {
                    hoveredNodeId = placed.node.nodeId
                    break
                }
            }
        }
        val focusHighlightNodeId = hoveredNodeId ?: visibleNodesList.firstOrNull { it.selected }?.nodeId

        // 收集当前焦点节点的一度上下游邻居，用于高亮关联节点边框
        val focusedNeighbors = HashSet<String>()
        if (focusHighlightNodeId != null) {
            for (edge in graph.edges) {
                if (edge.fromNodeId == focusHighlightNodeId) focusedNeighbors.add(edge.toNodeId)
                if (edge.toNodeId == focusHighlightNodeId) focusedNeighbors.add(edge.fromNodeId)
            }
        }

        // 1. 柔和三次贝塞尔曲线 + 智能聚焦降噪（边数多时弱化无关背景网至 9%，高亮关联链路与流束置于顶层）
        val denseGraph = graph.edges.size > 10
        for (pass in 0..1) {
            for ((eIdx, edge) in graph.edges.withIndex()) {
                val src = placedById[edge.fromNodeId] ?: continue
                val dst = placedById[edge.toNodeId] ?: continue
                val related = focusHighlightNodeId == null ||
                    edge.fromNodeId == focusHighlightNodeId ||
                    edge.toNodeId == focusHighlightNodeId
                val isHighlightPass = (pass == 1)
                if (related != isHighlightPass) continue

                val highlighted = related && focusHighlightNodeId != null
                val baseCol = PanelTheme.toneColor(edge.tone)
                val lineCol = when {
                    highlighted -> PanelTheme.lerpArgb(baseCol, PanelTheme.ACCENT_ORANGE, 0.35f)
                    related -> baseCol
                    denseGraph -> PanelTheme.withAlpha(baseCol, 0.09f)
                    else -> PanelTheme.withAlpha(baseCol, 0.22f)
                }
                val thick = when {
                    highlighted -> 1.65f
                    related -> 1.20f
                    denseGraph -> 0.72f
                    else -> 0.95f
                }

                if (edge.verticalChain || src.node.columnIndex == dst.node.columnIndex) {
                    SmoothVectorRenderer.drawSmoothConnector(
                        g,
                        src.centerX,
                        src.bottomY,
                        dst.centerX,
                        dst.topY,
                        lineCol,
                        thick,
                        edge.dashed,
                        true
                    )
                } else {
                    val x0 = src.rightPortX
                    val y0 = src.centerPortY
                    val x1 = dst.leftPortX
                    val y1 = dst.centerPortY
                    val spanX = max(18f, abs(x1 - x0))
                    val ctrlOffset = spanX * 0.46f
                    val cx0 = x0 + ctrlOffset
                    val cx1 = x1 - ctrlOffset

                    val showPulse = edge.animatedFlow && related && (!denseGraph || highlighted)
                    val beamCore = if (highlighted) PanelTheme.ACCENT_ORANGE else PanelTheme.ACCENT_SKY
                    val beamGlow = if (highlighted) PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.45f) else PanelTheme.ACCENT_SKY_GLOW
                    val phase = ((((motion.ageSeconds + eIdx * 0.23) * 0.48) % 1.0) + 1.0) % 1.0

                    if (related) {
                        SmoothVectorRenderer.drawSmoothRotatedDiamond(g, x0, y0, 2.0f, 0.785f, lineCol)
                    }
                    SmoothVectorRenderer.drawSmoothCubicBezier(
                        g,
                        x0,
                        y0,
                        cx0,
                        y0,
                        cx1,
                        y1,
                        x1,
                        y1,
                        lineCol,
                        thick,
                        edge.dashed,
                        related || !denseGraph,
                        showPulse,
                        phase.toFloat(),
                        beamCore,
                        beamGlow
                    )
                }
            }
        }

        // 2. 绘制所有抗锯齿斜切节点卡片与交互热区（避开顶部 21px 固定表头）
        for (placed in placedById.values) {
            val n = placed.node
            val py = placed.y
            if (py + placed.h < contentTop || py > y + h || placed.x + placed.w < x || placed.x > x + w) {
                continue
            }
            val interactive = n.selectable || n.directClickAction != null || n.doubleClickPivot != null || useCam
            val hovered = interactive && mouseInCanvas &&
                mouseX >= placed.x && mouseX < placed.x + placed.w &&
                mouseY >= py && mouseY < py + placed.h
            val hv = motion.widgetHover("topo.n.${n.nodeId}", hovered)

            val headerStr = n.headerKey?.let { tr(it, *n.headerArgs.toTypedArray()) }
            val line1Raw = if (n.primaryIsKey) tr(n.primaryText, *n.primaryArgs.toTypedArray()) else n.primaryText
            val line2Raw = if (n.secondaryIsKey) tr(n.secondaryText, *n.secondaryArgs.toTypedArray()) else n.secondaryText

            val isNeighbor = n.nodeId in focusedNeighbors
            val anchorCol = if (n.selected) PanelTheme.ACCENT_ORANGE else PanelTheme.toneColor(n.tone)
            val dotCol = PanelTheme.toneColor(n.tone)

            drawSchematicNode(
                g = g,
                font = font,
                x = placed.x,
                y = py,
                w = placed.w,
                h = placed.h,
                headerTag = headerStr,
                line1 = ellipsize(font, line1Raw, placed.w - 10),
                line2 = ellipsize(font, line2Raw, placed.w - 10),
                anchorColor = anchorCol,
                selected = n.selected,
                neighborHighlighted = isNeighbor,
                hoverAmount = hv,
                statusDotColor = dotCol
            )

            if (interactive || n.rawTooltip != null) {
                val hitX0 = max(x, placed.x)
                val hitY0 = max(contentTop, py)
                val hitX1 = min(x + w, placed.x + placed.w)
                val hitY1 = min(y + h, py + placed.h)
                if (hitX1 > hitX0 && hitY1 > hitY0) {
                    outTargets.add(
                        GraphClickTarget(
                            x = hitX0,
                            y = hitY0,
                            w = hitX1 - hitX0,
                            h = hitY1 - hitY0,
                            nodeId = n.nodeId,
                            rawTooltip = n.rawTooltip,
                            doubleClickPivot = n.doubleClickPivot
                        ) {
                            if (interactive) {
                                motion.triggerWidgetPress("topo.n.${n.nodeId}")
                            }
                            val fb = n.directClickAction?.invoke()
                            if (fb != null) {
                                onActionFeedback(fb)
                            } else if (n.selectable) {
                                onSelectNode(n.nodeId)
                            }
                        }
                    )
                }
            }
        }

        // 3. 顶置重绘画布固定表头条（防止向上平移/拖动的节点盖住表头文字）
        drawBlueprintHeaderBar(g, font, x, y, w, tr(graph.canvasHeaderKey), motion.ageSeconds)
    }

    private fun drawBlueprintCanvas(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        headerCaption: String,
        ageSeconds: Double
    ) {
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = h,
            bgColor = PanelTheme.PAPER_TOPO_CANVAS,
            borderColor = PanelTheme.LINE_CARD_BORDER,
            anchorColor = PanelTheme.INK_CONSOLE,
            anchorWidth = min(40, w - 12),
            chamferBottomRight = 6
        )

        val step = 18
        var gy = y + 22
        while (gy < y + h - 6) {
            var gx = x + 12
            while (gx < x + w - 6) {
                g.fill(gx, gy, gx + 1, gy + 1, PanelTheme.LINE_TOPO_GRID)
                gx += step
            }
            gy += step
        }
    }

    private fun drawBlueprintHeaderBar(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        headerCaption: String,
        ageSeconds: Double
    ) {
        g.fill(x + 1, y + 3, x + w - 1, y + 20, PanelTheme.PAPER_TOPO_CANVAS)
        g.fill(x + 2, y + 20, x + w - 2, y + 21, PanelTheme.LINE_HAIRLINE)
        val clippedCap = ellipsize(font, headerCaption, w - 20)
        g.drawString(font, clippedCap, x + 8, y + 7, PanelTheme.TEXT_CAPTION, false)
        val textW = font.width(clippedCap)
        val hatchX = x + textW + 14
        val hatchW = (x + w - 10) - hatchX
        if (hatchW > 20) {
            PanelTheme.drawDiagonalHatch(
                g = g,
                x = hatchX,
                y = y + 8,
                w = hatchW,
                h = 6,
                color = PanelTheme.LINE_HATCH,
                stepPx = 6f,
                thickness = 0.95f,
                phaseOffsetPx = (ageSeconds * 5.2).toFloat()
            )
        }
    }

    private fun drawSchematicNode(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        headerTag: String?,
        line1: String,
        line2: String,
        anchorColor: Int,
        selected: Boolean,
        neighborHighlighted: Boolean,
        hoverAmount: Float,
        statusDotColor: Int
    ) {
        val liftY = if (hoverAmount > 0.05f) (-hoverAmount * 1.2f).roundToInt() else 0
        val dy = y + liftY
        val bg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_CARD_HOVER, hoverAmount)
        val border = when {
            selected -> PanelTheme.ACCENT_ORANGE
            neighborHighlighted -> PanelTheme.ACCENT_SKY
            hoverAmount > 0.15f -> PanelTheme.INK_CONSOLE
            else -> PanelTheme.LINE_CARD_BORDER
        }
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = dy,
            w = w,
            h = h,
            bgColor = bg,
            borderColor = border,
            anchorColor = anchorColor,
            anchorWidth = min(24, w - 10),
            chamferBottomRight = 4,
            hatchOffsetShadow = selected || hoverAmount > 0.55f
        )

        PanelTheme.drawStatusDot(g, (x + w - 6).toFloat(), (dy + 7).toFloat(), radius = 2.2f, color = statusDotColor)

        if (headerTag != null && h >= 38) {
            g.drawString(font, ellipsize(font, headerTag, w - 14), x + 5, dy + 5, PanelTheme.TEXT_MUTED, false)
            g.drawString(font, line1, x + 5, dy + 16, PanelTheme.TEXT_INK, false)
            g.drawString(font, line2, x + 5, dy + 28, PanelTheme.TEXT_CAPTION, false)
        } else {
            val topPad = max(4, (h - 19) / 2)
            g.drawString(font, line1, x + 5, dy + topPad, PanelTheme.TEXT_INK, false)
            if (h >= 24) {
                g.drawString(font, line2, x + 5, dy + topPad + 11, PanelTheme.TEXT_CAPTION, false)
            }
        }
    }

    private fun ellipsize(font: Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 8) return ""
        if (font.width(text) <= maxWidth) return text
        val dots = ".."
        val targetW = (maxWidth - font.width(dots)).coerceAtLeast(4)
        return font.plainSubstrByWidth(text, targetW) + dots
    }
}
