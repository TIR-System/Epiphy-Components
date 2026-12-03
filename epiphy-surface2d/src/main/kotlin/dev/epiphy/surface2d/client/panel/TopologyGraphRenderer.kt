// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelTopologyGraphView
import dev.epiphy.api.panel.PanelTopologyNode
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.resources.language.I18n
import kotlin.math.abs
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
 * 通用纯数据节点连线拓扑图绘制器（GUI 基座原语：仅消费 `:epiphy-api` 的 [PanelTopologyGraphView]，不感知具体业务模块）。
 *
 * 工作机制与已知边界：
 * 1. 按 `columnIndex` 与 `rowOrder` 自动计算自适应多列节点布局，委托 [SmoothVectorRenderer] 绘制抗锯齿正交折线、
 *    方向箭头、沿激活路径流动的平滑圆点脉冲以及斜切铝塑节点卡片；
 * 2. 支持点击任意可选节点聚焦详情或直接触发节点绑定的门禁动作回调；
 * 3. 已知边界：单列同屏建议承载不超过 4 个纵向节点，以维持清晰的工程连线走廊与留白秩序。
 */
object TopologyGraphRenderer {

    data class GraphClickTarget(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val rawTooltip: String?,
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
        onSelectNode: (String) -> Unit,
        onActionFeedback: (PanelActionFeedback) -> Unit,
        outTargets: MutableList<GraphClickTarget>
    ) {
        drawBlueprintCanvas(g, font, x, y, w, h, tr(graph.canvasHeaderKey), motion.ageSeconds)
        if (w < 160 || h < 76 || graph.nodes.isEmpty()) return

        val innerX = x + 10
        val innerY = y + 22
        val innerW = w - 20
        val innerH = h - 28

        val numCols = graph.totalColumns.coerceIn(2, 5)
        val gapX = max(14, min(28, (innerW - numCols * 64) / max(1, numCols - 1)))
        val colW = ((innerW - gapX * (numCols - 1)) / numCols).coerceAtLeast(48)
        val centerY = innerY + innerH / 2

        val placedById = LinkedHashMap<String, PlacedNodeBox>(graph.nodes.size * 2)
        val byCol = graph.nodes.groupBy { it.columnIndex.coerceIn(0, numCols - 1) }

        for (colIdx in 0 until numCols) {
            val colNodes = byCol[colIdx].orEmpty().sortedBy { it.rowOrder }
            if (colNodes.isEmpty()) continue
            val colX = innerX + colIdx * (colW + gapX)
            val boxH = when {
                colNodes.size == 1 -> 44
                colNodes.size == 2 -> 38
                else -> 30
            }
            val gapY = if (colNodes.size <= 2) 8 else 6
            val totalColH = colNodes.size * boxH + (colNodes.size - 1) * gapY
            val startY = (centerY - totalColH / 2).coerceIn(innerY + 2, max(innerY + 2, y + h - totalColH - 4))

            for ((rIdx, node) in colNodes.withIndex()) {
                val ny = startY + rIdx * (boxH + gapY)
                placedById[node.nodeId] = PlacedNodeBox(node, colX, ny, colW, boxH)
            }
        }

        // 1. 先绘制所有抗锯齿正交连接线、方向箭头与流动信号圆点（单批提交）
        g.drawManaged {
            for ((eIdx, edge) in graph.edges.withIndex()) {
                val src = placedById[edge.fromNodeId] ?: continue
                val dst = placedById[edge.toNodeId] ?: continue
                val lineCol = PanelTheme.toneColor(edge.tone)

                if (edge.verticalChain || src.node.columnIndex == dst.node.columnIndex) {
                    SmoothVectorRenderer.drawSmoothConnector(
                        g,
                        src.centerX,
                        src.bottomY,
                        dst.centerX,
                        dst.topY,
                        lineCol,
                        1.2f,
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
                        color = lineCol,
                        dashed = edge.dashed,
                        animatePulse = edge.animatedFlow,
                        ageSeconds = motion.ageSeconds + eIdx * 0.22
                    )
                }
            }
        }

        // 2. 绘制所有抗锯齿斜切节点卡片与交互热区
        for (placed in placedById.values) {
            val n = placed.node
            val interactive = n.selectable || n.directClickAction != null
            val hovered = interactive &&
                mouseX >= placed.x && mouseX < placed.x + placed.w &&
                mouseY >= placed.y && mouseY < placed.y + placed.h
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
                y = placed.y,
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
                outTargets.add(
                    GraphClickTarget(placed.x, placed.y, placed.w, placed.h, n.rawTooltip) {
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

        // 精密工程图纸网格点（单批提交）
        g.drawManaged {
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

        // 顶部标题与右侧缓慢平流的抗锯齿 45° 工业斜纹条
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
                phaseOffsetPx = (ageSeconds * 4.5).toFloat()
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
        val bg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_CARD_HOVER, hoverAmount)
        val border = when {
            selected -> PanelTheme.ACCENT_ORANGE
            hoverAmount > 0.15f -> PanelTheme.INK_CONSOLE
            else -> PanelTheme.LINE_CARD_BORDER
        }
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = y,
            w = w,
            h = h,
            bgColor = bg,
            borderColor = border,
            anchorColor = anchorColor,
            anchorWidth = min(22, w - 10),
            chamferBottomRight = 4,
            hatchOffsetShadow = selected
        )

        PanelTheme.drawStatusDot(g, (x + w - 6).toFloat(), (y + 7).toFloat(), radius = 2.2f, color = statusDotColor)

        if (headerTag != null && h >= 38) {
            g.drawString(font, ellipsize(font, headerTag, w - 14), x + 5, y + 5, PanelTheme.TEXT_MUTED, false)
            g.drawString(font, line1, x + 5, y + 16, PanelTheme.TEXT_INK, false)
            g.drawString(font, line2, x + 5, y + 28, PanelTheme.TEXT_CAPTION, false)
        } else {
            val topPad = max(4, (h - 19) / 2)
            g.drawString(font, line1, x + 5, y + topPad, PanelTheme.TEXT_INK, false)
            if (h >= 24) {
                g.drawString(font, line2, x + 5, y + topPad + 11, PanelTheme.TEXT_CAPTION, false)
            }
        }
    }

    private fun drawOrthogonalConnectorWithPulse(
        g: GuiGraphics,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        color: Int,
        dashed: Boolean,
        animatePulse: Boolean,
        ageSeconds: Double
    ) {
        SmoothVectorRenderer.drawSmoothDisc(g, x0, y0, 1.8f, color)

        if (abs(y1 - y0) <= 2.5f || abs(x1 - x0) <= 8f) {
            SmoothVectorRenderer.drawSmoothConnector(g, x0, y0, x1, y1, color, 1.3f, dashed, true)
            if (animatePulse && !dashed) {
                val t = ((ageSeconds * 0.70) % 1.0).toFloat()
                val px = x0 + (x1 - x0) * t
                val py = y0 + (y1 - y0) * t
                SmoothVectorRenderer.drawSmoothDisc(g, px, py, 2.3f, PanelTheme.ACCENT_ORANGE)
            }
            return
        }

        val midX = (x0 + x1) * 0.5f
        SmoothVectorRenderer.drawSmoothConnector(g, x0, y0, midX, y0, color, 1.3f, dashed, false)
        SmoothVectorRenderer.drawSmoothConnector(g, midX, y0, midX, y1, color, 1.3f, dashed, false)
        SmoothVectorRenderer.drawSmoothConnector(g, midX, y1, x1, y1, color, 1.3f, dashed, true)

        if (animatePulse && !dashed) {
            val l1 = hypot(midX - x0, 0f)
            val l2 = abs(y1 - y0)
            val l3 = hypot(x1 - midX, 0f)
            val total = (l1 + l2 + l3).coerceAtLeast(1f)
            val d = (((ageSeconds * 0.68) % 1.0).toFloat()) * total
            val (px, py) = when {
                d <= l1 -> (x0 + (midX - x0) * (d / max(1f, l1))) to y0
                d <= l1 + l2 -> midX to (y0 + (y1 - y0) * ((d - l1) / max(1f, l2)))
                else -> (midX + (x1 - midX) * ((d - l1 - l2) / max(1f, l3))) to y1
            }
            SmoothVectorRenderer.drawSmoothDisc(g, px, py, 2.3f, PanelTheme.ACCENT_ORANGE)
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
