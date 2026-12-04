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
import kotlin.math.hypot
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
 * 面向整体结构全景图的平滑二维相机（支持左键拖拽平移、以光标为中心的滚轮缩放及阻尼复位）。
 *
 * 已知边界：
 * - 仅在 [PanelTopologyGraphView.interactiveCamera] 为 `true` 时生效；缩放范围限制在 `[0.55f, 1.65f]`。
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

    fun step(dtSec: Float) {
        val alpha = (1.0 - exp((-dtSec * 14.0).toDouble())).toFloat().coerceIn(0.05f, 1f)
        panX += (targetPanX - panX) * alpha
        panY += (targetPanY - panY) * alpha
        zoom += (targetZoom - zoom) * alpha
    }

    fun panBy(dx: Float, dy: Float) {
        targetPanX = (targetPanX + dx).coerceIn(-620f, 620f)
        targetPanY = (targetPanY + dy).coerceIn(-520f, 520f)
    }

    fun zoomAt(factor: Float, cursorLocalX: Float, cursorLocalY: Float) {
        val prevZoom = targetZoom
        val nextZoom = (prevZoom * factor).coerceIn(0.55f, 1.65f)
        if (abs(nextZoom - prevZoom) < 1e-4f) return
        val ratio = nextZoom / prevZoom
        targetPanX = (cursorLocalX - (cursorLocalX - targetPanX) * ratio).coerceIn(-620f, 620f)
        targetPanY = (cursorLocalY - (cursorLocalY - targetPanY) * ratio).coerceIn(-520f, 520f)
        targetZoom = nextZoom
    }

    fun reset() {
        targetPanX = 0f
        targetPanY = 0f
        targetZoom = 1f
    }

    fun snapReset() {
        panX = 0f
        panY = 0f
        zoom = 1f
        targetPanX = 0f
        targetPanY = 0f
        targetZoom = 1f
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

        val placedById = LinkedHashMap<String, PlacedNodeBox>(graph.nodes.size * 2)
        val byCol = graph.nodes.groupBy { it.columnIndex.coerceIn(0, numCols - 1) }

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
            val sx = if (useCam) (x + ((worldColX - x) * camZoom + camPanX)).roundToInt() else worldColX

            for ((rIdx, node) in colNodes.withIndex()) {
                val staggerY = motion.cardStaggerOffsetY(staggerIdx++).roundToInt()
                val sy = baseStartY + rIdx * stepY + staggerY
                placedById[node.nodeId] = PlacedNodeBox(node, sx, sy, sw, sh)
            }
        }

        // 仅当光标位于拓扑画布内部时才判定悬停节点，防止画布外光标误高亮
        val mouseInCanvas = mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h
        var hoveredNodeId: String? = null
        if (mouseInCanvas) {
            for (placed in placedById.values) {
                if (mouseX >= placed.x && mouseX < placed.x + placed.w && mouseY >= placed.y && mouseY < placed.y + placed.h) {
                    hoveredNodeId = placed.node.nodeId
                    break
                }
            }
        }
        val focusHighlightNodeId = hoveredNodeId ?: graph.nodes.firstOrNull { it.selected }?.nodeId

        // 1. 多轨分道正交路由（Multi-Lane Bus Routing）：为同列间隙内的不同折线分配独立垂直通道，避免多条竖线段堆叠重合
        val gapGroups = HashMap<Long, MutableList<Int>>()
        for ((eIdx, edge) in graph.edges.withIndex()) {
            val src = placedById[edge.fromNodeId] ?: continue
            val dst = placedById[edge.toNodeId] ?: continue
            if (edge.verticalChain || src.node.columnIndex == dst.node.columnIndex) continue
            if (abs(dst.centerPortY - src.centerPortY) <= 2.5f) continue
            val gapKey = (src.node.columnIndex.toLong() shl 16) or (dst.node.columnIndex.toLong() and 0xFFFFL)
            gapGroups.computeIfAbsent(gapKey) { ArrayList() }.add(eIdx)
        }
        val laneRatioByEdgeIdx = FloatArray(graph.edges.size) { 0.5f }
        for (edgeIndices in gapGroups.values) {
            // 按源节点 Y 与目标节点 Y 排序分配独立车道，减少交叉与重合
            edgeIndices.sortWith(compareBy<Int> { idx ->
                placedById[graph.edges[idx].fromNodeId]?.centerPortY ?: 0f
            }.thenBy { idx ->
                placedById[graph.edges[idx].toNodeId]?.centerPortY ?: 0f
            })
            val count = edgeIndices.size
            for ((slotIdx, eIdx) in edgeIndices.withIndex()) {
                laneRatioByEdgeIdx[eIdx] = if (count <= 1) {
                    0.5f
                } else {
                    0.18f + 0.64f * (slotIdx.toFloat() / (count - 1).toFloat())
                }
            }
        }

        // 两阶段分层绘制：先绘制非关联背景边，后绘制关联高亮边与定向能量流束（确保焦点链路永远清晰浮在最顶层）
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
                val lineCol = if (related) baseCol else PanelTheme.withAlpha(baseCol, 0.24f)
                val thick = if (highlighted) 1.55f else 1.15f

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
                    drawOrthogonalConnectorWithPulse(
                        g = g,
                        x0 = src.rightPortX,
                        y0 = src.centerPortY,
                        x1 = dst.leftPortX,
                        y1 = dst.centerPortY,
                        laneRatio = laneRatioByEdgeIdx[eIdx],
                        color = lineCol,
                        thickness = thick,
                        dashed = edge.dashed,
                        animatePulse = edge.animatedFlow && related,
                        highlighted = highlighted,
                        ageSeconds = motion.ageSeconds + eIdx * 0.27
                    )
                }
            }
        }

        // 2. 绘制所有抗锯齿斜切节点卡片与交互热区
        for (placed in placedById.values) {
            val n = placed.node
            val py = placed.y
            if (py + placed.h < y || py > y + h || placed.x + placed.w < x || placed.x > x + w) {
                continue
            }
            val interactive = n.selectable || n.directClickAction != null || n.doubleClickPivot != null
            val hovered = interactive && mouseInCanvas &&
                mouseX >= placed.x && mouseX < placed.x + placed.w &&
                mouseY >= py && mouseY < py + placed.h
            val hv = motion.widgetHover("topo.n.${n.nodeId}", hovered)

            val headerStr = n.headerKey?.let { tr(it, *n.headerArgs.toTypedArray()) }
            val line1Raw = if (n.primaryIsKey) tr(n.primaryText, *n.primaryArgs.toTypedArray()) else n.primaryText
            val line2Raw = if (n.secondaryIsKey) tr(n.secondaryText, *n.secondaryArgs.toTypedArray()) else n.secondaryText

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
                hoverAmount = hv,
                statusDotColor = dotCol
            )

            if (interactive || n.rawTooltip != null) {
                // 严格将节点热区裁剪在画布内部，防止画布外区域被不可见节点劫持点击
                val hitX0 = max(x, placed.x)
                val hitY0 = max(y, py)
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

        val clippedCap = ellipsize(font, headerCaption, w - 20)
        g.drawString(font, clippedCap, x + 8, y + 6, PanelTheme.TEXT_CAPTION, false)
        val textW = font.width(clippedCap)
        val hatchX = x + textW + 14
        val hatchW = (x + w - 10) - hatchX
        if (hatchW > 20) {
            PanelTheme.drawDiagonalHatch(
                g = g,
                x = hatchX,
                y = y + 7,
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
        hoverAmount: Float,
        statusDotColor: Int
    ) {
        val liftY = if (hoverAmount > 0.05f) (-hoverAmount * 1.2f).roundToInt() else 0
        val dy = y + liftY
        val bg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_CARD_HOVER, hoverAmount)
        val border = when {
            selected -> PanelTheme.ACCENT_ORANGE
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

    private fun drawOrthogonalConnectorWithPulse(
        g: GuiGraphics,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        laneRatio: Float,
        color: Int,
        thickness: Float,
        dashed: Boolean,
        animatePulse: Boolean,
        highlighted: Boolean,
        ageSeconds: Double
    ) {
        // 源端口工业菱形微节点
        SmoothVectorRenderer.drawSmoothRotatedDiamond(g, x0, y0, 2.1f, 0.785f, color)

        val beamCore = if (highlighted) PanelTheme.ACCENT_ORANGE else PanelTheme.ACCENT_SKY
        val beamGlow = if (highlighted) PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.45f) else PanelTheme.ACCENT_SKY_GLOW
        val beamWidth = if (highlighted) 1.50f else 1.20f

        if (abs(y1 - y0) <= 2.5f || abs(x1 - x0) <= 10f) {
            SmoothVectorRenderer.drawSmoothConnector(g, x0, y0, x1, y1, color, thickness, dashed, true)
            if (animatePulse && !dashed) {
                val phase = (((ageSeconds * 0.52) % 1.0) + 1.0) % 1.0
                SmoothVectorRenderer.drawDirectionalEnergyBeam(g, x0, y0, x1 - 4f, y1, phase.toFloat(), beamCore, beamGlow, beamWidth)
                if (phase > 0.84) {
                    val burst = ((phase - 0.84) / 0.16).toFloat().coerceIn(0f, 1f)
                    SmoothVectorRenderer.drawSmoothRotatedDiamond(
                        g,
                        x1 - 2f,
                        y1,
                        2.0f + burst * 1.3f,
                        0.785f,
                        PanelTheme.withAlpha(beamCore, 1f - burst * 0.65f)
                    )
                }
            }
            return
        }

        // 多轨分道：将垂直拐点按 laneRatio 分布于 [x0 + 7, x1 - 11] 独立通道内
        val usableSpan = (x1 - x0 - 18f).coerceAtLeast(2f)
        val midX = x0 + 7f + usableSpan * laneRatio.coerceIn(0.08f, 0.92f)
        SmoothVectorRenderer.drawSmoothConnector(g, x0, y0, midX, y0, color, thickness, dashed, false)
        SmoothVectorRenderer.drawSmoothConnector(g, midX, y0, midX, y1, color, thickness, dashed, false)
        SmoothVectorRenderer.drawSmoothConnector(g, midX, y1, x1, y1, color, thickness, dashed, true)

        if (animatePulse && !dashed) {
            val l1 = hypot(midX - x0, 0f)
            val l2 = abs(y1 - y0)
            val l3 = hypot(x1 - midX, 0f)
            val total = (l1 + l2 + l3).coerceAtLeast(1f)
            val phase = (((ageSeconds * 0.48) % 1.0) + 1.0) % 1.0
            val d = phase.toFloat() * total
            when {
                d <= l1 -> {
                    val segT = (d / max(1f, l1)).coerceIn(0f, 1f)
                    SmoothVectorRenderer.drawDirectionalEnergyBeam(g, x0, y0, midX, y0, segT, beamCore, beamGlow, beamWidth)
                }
                d <= l1 + l2 -> {
                    val segT = ((d - l1) / max(1f, l2)).coerceIn(0f, 1f)
                    SmoothVectorRenderer.drawDirectionalEnergyBeam(g, midX, y0, midX, y1, segT, beamCore, beamGlow, beamWidth)
                }
                else -> {
                    val segT = ((d - l1 - l2) / max(1f, l3)).coerceIn(0f, 1f)
                    SmoothVectorRenderer.drawDirectionalEnergyBeam(g, midX, y1, x1 - 4f, y1, segT, beamCore, beamGlow, beamWidth)
                    if (segT > 0.78f) {
                        val burst = ((segT - 0.78f) / 0.22f).coerceIn(0f, 1f)
                        SmoothVectorRenderer.drawSmoothRotatedDiamond(
                            g,
                            x1 - 2f,
                            y1,
                            2.0f + burst * 1.4f,
                            0.785f,
                            PanelTheme.withAlpha(beamCore, 1f - burst * 0.65f)
                        )
                    }
                }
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
