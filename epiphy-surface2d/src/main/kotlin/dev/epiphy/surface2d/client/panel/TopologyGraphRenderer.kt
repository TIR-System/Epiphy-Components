// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.panel.PanelActionFeedback
import dev.epiphy.api.panel.PanelMetricTone
import dev.epiphy.api.panel.PanelTopologyEdge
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
 * 面向交互式拓扑图的平滑二维相机：支持真实包围盒自适应居中缩放（Auto-Fit）与手动缩放。
 * 支持单节点独立拖拽和显式隐藏。自动适配以当前画布节点边界为准。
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

    private var fitPanX: Float = 0f
    private var fitPanY: Float = 0f
    private var fitZoom: Float = 1f
    private var minimumZoom: Float = 0.25f
    private var hasComputedFit: Boolean = false
    internal var pendingInitialFit: Boolean = true
    private var pendingFocusNodeId: String? = null

    private val nodeOffsets = HashMap<String, FloatArray>()
    private val hiddenNodes = LinkedHashSet<String>()
    internal var visibilityRevision = 0
        private set

    fun step(dtSec: Float) {
        val alpha = (1.0 - exp((-dtSec * 14.0).toDouble())).toFloat().coerceIn(0.05f, 1f)
        panX += (targetPanX - panX) * alpha
        panY += (targetPanY - panY) * alpha
        zoom += (targetZoom - zoom) * alpha
    }

    fun panBy(dx: Float, dy: Float) {
        pendingInitialFit = false
        targetPanX = targetPanX + dx
        targetPanY = targetPanY + dy
    }

    fun zoomAt(factor: Float, cursorLocalX: Float, cursorLocalY: Float) {
        pendingInitialFit = false
        val prevZoom = targetZoom
        val nextZoom = (prevZoom * factor).coerceIn(minimumZoom, 2.60f)
        if (abs(nextZoom - prevZoom) < 1e-4f) return
        val ratio = nextZoom / prevZoom
        targetPanX = cursorLocalX - (cursorLocalX - targetPanX) * ratio
        targetPanY = cursorLocalY - (cursorLocalY - targetPanY) * ratio
        targetZoom = nextZoom
    }

    fun requestFocusNode(nodeId: String?) {
        pendingFocusNodeId = nodeId?.takeIf { it.isNotBlank() }
    }

    internal fun consumePendingFocusNodeId(): String? {
        val id = pendingFocusNodeId
        pendingFocusNodeId = null
        return id
    }

    internal fun focusOnLocalPoint(localX: Float, localY: Float, canvasW: Int, canvasH: Int) {
        val focusZoom = max(0.75f, targetZoom.coerceIn(0.45f, 1.15f))
        val targetCenterX = canvasW * 0.5f
        val targetCenterY = 21f + (canvasH - 21f) * 0.5f
        targetZoom = focusZoom
        targetPanX = targetCenterX - localX * focusZoom
        targetPanY = targetCenterY - localY * focusZoom
        pendingInitialFit = false
    }

    internal fun updateContentFit(
        minLocalX: Float,
        minLocalY: Float,
        maxLocalX: Float,
        maxLocalY: Float,
        canvasW: Int,
        canvasH: Int,
        anchorFocusY: Float = Float.NaN
    ) {
        val contentW = (maxLocalX - minLocalX).coerceAtLeast(40f)
        val contentH = (maxLocalY - minLocalY).coerceAtLeast(32f)
        val availW = (canvasW - 26).coerceAtLeast(60).toFloat()
        val availH = (canvasH - 36).coerceAtLeast(44).toFloat()
        val zX = availW / contentW
        val zY = availH / contentH
        // 设定可读缩放保底（>= 0.45f），杜绝大整合包上千节点自动缩成 0%~4% 竖条码柱
        val rawFit = min(zX, zY)
        val idealZoom = min(1.05f, max(0.45f, rawFit))
        minimumZoom = 0.25f

        val contentCenterX = (minLocalX + maxLocalX) * 0.5f
        val contentCenterY = if (rawFit < 0.45f) {
            if (anchorFocusY.isFinite()) {
                anchorFocusY
            } else {
                minLocalY + (availH / idealZoom) * 0.44f
            }
        } else {
            (minLocalY + maxLocalY) * 0.5f
        }
        val targetCenterX = canvasW * 0.5f
        val targetCenterY = 21f + (canvasH - 21f) * 0.5f

        fitZoom = idealZoom
        fitPanX = targetCenterX - contentCenterX * idealZoom
        fitPanY = targetCenterY - contentCenterY * idealZoom
        hasComputedFit = true

        if (pendingInitialFit) {
            pendingInitialFit = false
            zoom = fitZoom
            panX = fitPanX
            panY = fitPanY
            targetZoom = fitZoom
            targetPanX = fitPanX
            targetPanY = fitPanY
        }
    }

    /**
     * 平滑缩放并居中到当前可见节点的真实包围盒。
     */
    fun fitToContent() {
        if (hasComputedFit) {
            targetZoom = fitZoom
            targetPanX = fitPanX
            targetPanY = fitPanY
        } else {
            pendingInitialFit = true
            targetZoom = 1f
            targetPanX = 0f
            targetPanY = 0f
        }
    }

    fun dragNodeBy(nodeId: String, dxScreen: Float, dyScreen: Float) {
        val z = zoom.coerceAtLeast(minimumZoom)
        val arr = nodeOffsets.computeIfAbsent(nodeId) { FloatArray(2) }
        arr[0] = (arr[0] + dxScreen / z).coerceIn(-2400f, 2400f)
        arr[1] = (arr[1] + dyScreen / z).coerceIn(-2400f, 2400f)
    }

    fun nodeOffsetX(nodeId: String): Float = nodeOffsets[nodeId]?.get(0) ?: 0f

    fun nodeOffsetY(nodeId: String): Float = nodeOffsets[nodeId]?.get(1) ?: 0f

    fun hasCustomNodeOffsets(): Boolean = nodeOffsets.isNotEmpty()

    fun hideNode(nodeId: String) {
        if (hiddenNodes.add(nodeId)) visibilityRevision++
    }

    fun unhideNode(nodeId: String) {
        if (hiddenNodes.remove(nodeId)) visibilityRevision++
    }

    fun isNodeHidden(nodeId: String): Boolean = nodeId in hiddenNodes

    fun hiddenCount(): Int = hiddenNodes.size

    fun restoreHiddenNodes() {
        if (hiddenNodes.isNotEmpty()) {
            hiddenNodes.clear()
            visibilityRevision++
        }
        pendingInitialFit = true
    }

    fun pinNode(nodeId: String) {
        val id = nodeId.trim()
        if (id.isEmpty()) return
        unhideNode(id)
        val suffix = ":$id"
        val matched = hiddenNodes.filter { it.endsWith(suffix) }
        for (m in matched) {
            unhideNode(m)
        }
    }

    fun pinNodes(nodeIds: Iterable<String>) {
        for (raw in nodeIds) {
            val id = raw.trim()
            if (id.isNotEmpty()) {
                unhideNode(id)
            }
        }
    }

    fun reset() {
        targetPanX = 0f
        targetPanY = 0f
        targetZoom = 1f
        nodeOffsets.clear()
        if (hiddenNodes.isNotEmpty()) {
            hiddenNodes.clear()
            visibilityRevision++
        }
        hasComputedFit = false
        pendingInitialFit = true
    }

    fun snapReset() {
        panX = 0f
        panY = 0f
        zoom = 1f
        targetPanX = 0f
        targetPanY = 0f
        targetZoom = 1f
        nodeOffsets.clear()
        if (hiddenNodes.isNotEmpty()) {
            hiddenNodes.clear()
            visibilityRevision++
        }
        hasComputedFit = false
        pendingInitialFit = true
    }
}

/**
 * 通用纯数据节点连线拓扑图绘制器（GUI 基座原语：仅消费 `:epiphy-api` 的 [PanelTopologyGraphView]，不感知具体业务模块）。
 *
 * 图快照和显式隐藏状态变化时重建布局。相机平移和缩放只改变坐标与细节层级。
 * 有序链保持原来的节点次序，其余列按相邻连线排序。
 *
 * 已知边界：很大的图在适应画布后以独立标记显示节点，局部标签需放大查看。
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
        val h: Int,
        val degree: Int
    ) {
        val leftPortX: Float get() = x.toFloat()
        val rightPortX: Float get() = (x + w).toFloat()
        val centerPortY: Float get() = (y + h * 0.5f)
        val centerX: Float get() = (x + w * 0.5f)
        val topY: Float get() = y.toFloat()
        val bottomY: Float get() = (y + h).toFloat()

        fun outPortY(slotIndex: Int, totalSlots: Int): Float {
            if (totalSlots <= 1) return centerPortY
            val ratio = 0.22f + 0.56f * (slotIndex.toFloat() / (totalSlots - 1).toFloat())
            return y + h * ratio
        }

        fun inPortY(slotIndex: Int, totalSlots: Int): Float {
            if (totalSlots <= 1) return centerPortY
            val ratio = 0.20f + 0.60f * (slotIndex.toFloat() / (totalSlots - 1).toFloat())
            return y + h * ratio
        }
    }

    internal class CachedLayoutTopology(
        val graph: PanelTopologyGraphView,
        val columnCount: Int,
        val camera: GraphCamera2D?,
        val visibilityRevision: Int,
        val orderedNodesByCol: Array<List<PanelTopologyNode>>,
        val effectiveEdges: List<PanelTopologyEdge>,
        val degreeById: Map<String, Int>
    )

    private var cachedTopology: CachedLayoutTopology? = null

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
        drawBlueprintCanvas(g, x, y, w, h)
        if (w < 150 || h < 72 || graph.nodes.isEmpty()) {
            drawBlueprintHeaderBar(g, font, x, y, w, tr(graph.canvasHeaderKey), motion.ageSeconds)
            return
        }

        val useCam = graph.interactiveCamera && camera != null
        val numCols = graph.totalColumns.coerceIn(2, 5)
        val topo = resolvePreparedTopology(graph, numCols, if (useCam) camera else null)

        val padX = 12
        val topHeaderH = 21
        val innerW = max(100, w - padX * 2)
        val innerH = max(54, h - topHeaderH - 8)
        val gapX = max(24, min(46, (innerW - numCols * 88) / max(1, numCols - 1)))
        val colW = ((innerW - gapX * (numCols - 1)) / numCols).coerceAtLeast(68)
        val localCenterY = topHeaderH + 4 + innerH * 0.5f

        // 先在未缩放局部坐标系（相对画布左上角 x, y）计算每一列的自然位置与总包围盒，供 Auto-Fit 精确适配
        var minLocalX = Float.POSITIVE_INFINITY
        var minLocalY = Float.POSITIVE_INFINITY
        var maxLocalX = Float.NEGATIVE_INFINITY
        var maxLocalY = Float.NEGATIVE_INFINITY

        val localBoxSpecs = ArrayList<Triple<PanelTopologyNode, Float, Float>>(graph.nodes.size + 2)
        val localSizeSpecs = ArrayList<Pair<Int, Int>>(graph.nodes.size + 2)

        for (colIdx in 0 until numCols) {
            val colNodes = topo.orderedNodesByCol[colIdx]
            if (colNodes.isEmpty()) continue
            val localColX = (padX + colIdx * (colW + gapX)).toFloat()
            val boxH = when {
                colNodes.size == 1 -> 44
                colNodes.size == 2 -> 38
                colNodes.size <= 4 -> 33
                colNodes.size <= 8 -> 29
                else -> 26
            }
            val gapY = if (colNodes.size <= 4) 8 else 6
            val totalColH = colNodes.size * (boxH + gapY) - gapY
            val localStartY = if (useCam) {
                localCenterY - totalColH * 0.5f
            } else {
                (localCenterY - totalColH * 0.5f).coerceIn(
                    (topHeaderH + 3).toFloat(),
                    max((topHeaderH + 3).toFloat(), (h - totalColH - 4).toFloat())
                )
            }
            for ((rIdx, node) in colNodes.withIndex()) {
                val dragX = if (useCam) camera!!.nodeOffsetX(node.nodeId) else 0f
                val dragY = if (useCam) camera!!.nodeOffsetY(node.nodeId) else 0f
                val lx = localColX + dragX
                val ly = localStartY + rIdx * (boxH + gapY) + dragY
                localBoxSpecs.add(Triple(node, lx, ly))
                localSizeSpecs.add(colW to boxH)
                if (lx < minLocalX) minLocalX = lx
                if (ly < minLocalY) minLocalY = ly
                if (lx + colW > maxLocalX) maxLocalX = lx + colW
                if (ly + boxH > maxLocalY) maxLocalY = ly + boxH
            }
        }

        if (useCam && minLocalX.isFinite()) {
            var anchorY = Float.NaN
            val focusReq = camera!!.consumePendingFocusNodeId()
            var focusFoundX = Float.NaN
            var focusFoundY = Float.NaN
            for (i in localBoxSpecs.indices) {
                val (node, lx, ly) = localBoxSpecs[i]
                val (bw, bh) = localSizeSpecs[i]
                if (node.selected && !anchorY.isFinite()) {
                    anchorY = ly + bh * 0.5f
                }
                if (focusReq != null && (node.nodeId == focusReq || node.nodeId.endsWith(":$focusReq") || node.rawTooltip == focusReq)) {
                    focusFoundX = lx + bw * 0.5f
                    focusFoundY = ly + bh * 0.5f
                }
            }
            camera.updateContentFit(minLocalX, minLocalY, maxLocalX, maxLocalY, w, h, anchorY)
            if (focusFoundX.isFinite() && focusFoundY.isFinite()) {
                camera.focusOnLocalPoint(focusFoundX, focusFoundY, w, h)
            }
        }

        val camZoom = if (useCam) camera!!.zoom else 1f
        val camPanX = if (useCam) camera!!.panX else 0f
        val camPanY = if (useCam) camera!!.panY else 0f

        val placedById = LinkedHashMap<String, PlacedNodeBox>(localBoxSpecs.size * 2)
        val visibleNodesOrdered = ArrayList<PanelTopologyNode>(localBoxSpecs.size)
        for (i in localBoxSpecs.indices) {
            val (node, lx, ly) = localBoxSpecs[i]
            val (bw, bh) = localSizeSpecs[i]
            val staggerY = motion.cardStaggerOffsetY(i.coerceAtMost(6))
            val sx = if (useCam) (x + lx * camZoom + camPanX).roundToInt() else (x + lx.roundToInt())
            val sy = if (useCam) (y + (ly + staggerY) * camZoom + camPanY).roundToInt() else (y + (ly + staggerY).roundToInt())
            val sw = if (useCam) max(1, (bw * camZoom).roundToInt()) else bw
            val sh = if (useCam) max(1, (bh * camZoom).roundToInt()) else bh
            val deg = topo.degreeById[node.nodeId] ?: 0
            placedById[node.nodeId] = PlacedNodeBox(node, sx, sy, sw, sh, deg)
            visibleNodesOrdered.add(node)
        }

        // 光标悬停判定（避开顶部 21px 固定蓝图表头）
        val contentTop = y + topHeaderH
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
        val focusHighlightNodeId = hoveredNodeId ?: visibleNodesOrdered.firstOrNull { it.selected }?.nodeId

        val focusedNeighbors = HashSet<String>()
        if (focusHighlightNodeId != null) {
            for (edge in topo.effectiveEdges) {
                if (edge.fromNodeId == focusHighlightNodeId) focusedNeighbors.add(edge.toNodeId)
                if (edge.toNodeId == focusHighlightNodeId) focusedNeighbors.add(edge.fromNodeId)
            }
        }

        // 预计算每个节点的出边/入边端口扇出序号（按对端 Y 坐标排序，消除单点并发重叠）
        val outEdgesByNode = HashMap<String, MutableList<Int>>()
        val inEdgesByNode = HashMap<String, MutableList<Int>>()
        for ((eIdx, edge) in topo.effectiveEdges.withIndex()) {
            if (edge.verticalChain) continue
            val src = placedById[edge.fromNodeId] ?: continue
            val dst = placedById[edge.toNodeId] ?: continue
            if (src.node.columnIndex == dst.node.columnIndex) continue
            outEdgesByNode.computeIfAbsent(edge.fromNodeId) { ArrayList(4) }.add(eIdx)
            inEdgesByNode.computeIfAbsent(edge.toNodeId) { ArrayList(4) }.add(eIdx)
        }
        val outPortSlot = IntArray(topo.effectiveEdges.size)
        val outPortTotal = IntArray(topo.effectiveEdges.size)
        val inPortSlot = IntArray(topo.effectiveEdges.size)
        val inPortTotal = IntArray(topo.effectiveEdges.size)

        for ((_, list) in outEdgesByNode) {
            list.sortBy { idx -> placedById[topo.effectiveEdges[idx].toNodeId]?.centerPortY ?: 0f }
            for ((slot, eIdx) in list.withIndex()) {
                outPortSlot[eIdx] = slot
                outPortTotal[eIdx] = list.size
            }
        }
        for ((_, list) in inEdgesByNode) {
            list.sortBy { idx -> placedById[topo.effectiveEdges[idx].fromNodeId]?.centerPortY ?: 0f }
            for ((slot, eIdx) in list.withIndex()) {
                inPortSlot[eIdx] = slot
                inPortTotal[eIdx] = list.size
            }
        }

        // 1. 绘制三次贝塞尔曲线：保留柔和雾钢浅蓝灰底网（非关联边不隐藏），焦点关联链路置顶高亮 + 视口外包围盒裁剪
        val denseGraph = topo.effectiveEdges.size > 10
        val clipMinX = (x - 8).toFloat()
        val clipMaxX = (x + w + 8).toFloat()
        val clipMinY = (contentTop - 8).toFloat()
        val clipMaxY = (y + h + 8).toFloat()

        for (pass in 0..1) {
            for ((eIdx, edge) in topo.effectiveEdges.withIndex()) {
                val src = placedById[edge.fromNodeId] ?: continue
                val dst = placedById[edge.toNodeId] ?: continue
                val related = focusHighlightNodeId == null ||
                    edge.fromNodeId == focusHighlightNodeId ||
                    edge.toNodeId == focusHighlightNodeId
                val isHighlightPass = (pass == 1)
                if (related != isHighlightPass) continue

                val highlighted = related && focusHighlightNodeId != null
                val baseCol = PanelTheme.toneColor(edge.tone)
                val ambientBlend = PanelTheme.lerpArgb(baseCol, PanelTheme.ACCENT_SKY, 0.45f)
                val lineCol = when {
                    highlighted -> PanelTheme.lerpArgb(baseCol, PanelTheme.ACCENT_ORANGE, 0.32f)
                    related -> baseCol
                    denseGraph -> PanelTheme.withAlpha(ambientBlend, 0.13f)
                    else -> PanelTheme.withAlpha(ambientBlend, 0.25f)
                }
                val thick = when {
                    highlighted -> 1.68f
                    related -> 1.18f
                    denseGraph -> 0.78f
                    else -> 0.96f
                }

                if (edge.verticalChain || src.node.columnIndex == dst.node.columnIndex) {
                    val x0 = src.centerX
                    val y0 = src.bottomY
                    val x1 = dst.centerX
                    val y1 = dst.topY
                    if (max(x0, x1) < clipMinX || min(x0, x1) > clipMaxX || max(y0, y1) < clipMinY || min(y0, y1) > clipMaxY) {
                        continue
                    }
                    SmoothVectorRenderer.drawSmoothConnector(g, x0, y0, x1, y1, lineCol, thick, edge.dashed, true)
                } else {
                    val x0 = src.rightPortX
                    val y0 = src.outPortY(outPortSlot[eIdx], outPortTotal[eIdx])
                    val x1 = dst.leftPortX
                    val y1 = dst.inPortY(inPortSlot[eIdx], inPortTotal[eIdx])
                    if (max(x0, x1) < clipMinX || min(x0, x1) > clipMaxX || max(y0, y1) < clipMinY || min(y0, y1) > clipMaxY) {
                        continue
                    }
                    val spanX = max(18f, abs(x1 - x0))
                    val ctrlOffset = spanX * 0.44f
                    val cx0 = x0 + ctrlOffset
                    val cx1 = x1 - ctrlOffset

                    val showPulse = edge.animatedFlow && related && (!denseGraph || highlighted)
                    val beamCore = if (highlighted) PanelTheme.ACCENT_ORANGE else PanelTheme.ACCENT_SKY_BRIGHT
                    val beamGlow = if (highlighted) PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.45f) else PanelTheme.ACCENT_SKY_GLOW
                    val phase = ((((motion.ageSeconds + eIdx * 0.23) * 0.48) % 1.0) + 1.0) % 1.0

                    if (related && camZoom >= 0.52f) {
                        SmoothVectorRenderer.drawSmoothRotatedDiamond(g, x0, y0, 1.95f, 0.785f, lineCol)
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
                        (related || !denseGraph) && camZoom >= 0.46f,
                        showPulse,
                        phase.toFloat(),
                        beamCore,
                        beamGlow
                    )
                }
            }
        }

        // 2. 绘制语义缩放（Semantic LOD）抗锯齿节点卡片与点击热区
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

            val showText = placed.h >= 12 && placed.w >= 22
            val headerStr = if (showText) n.headerKey?.let { tr(it, *n.headerArgs.toTypedArray()) } else null
            val line1Raw = when {
                !showText -> ""
                n.primaryIsKey -> tr(n.primaryText, *n.primaryArgs.toTypedArray())
                else -> n.primaryText
            }
            val line2Raw = when {
                !showText -> ""
                n.secondaryIsKey -> tr(n.secondaryText, *n.secondaryArgs.toTypedArray())
                else -> n.secondaryText
            }

            val isNeighbor = n.nodeId in focusedNeighbors
            val anchorCol = when {
                n.selected -> PanelTheme.ACCENT_ORANGE
                else -> PanelTheme.toneColor(n.tone)
            }
            val dotCol = PanelTheme.toneColor(n.tone)

            drawSchematicNodeSemanticLod(
                g = g,
                font = font,
                x = placed.x,
                y = py,
                w = placed.w,
                h = placed.h,
                zoom = if (useCam) camZoom else 1f,
                degree = placed.degree,
                headerTag = headerStr,
                line1Raw = line1Raw,
                line2Raw = line2Raw,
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

        // 3. 画布上下缘 9px 柔和纸色渐隐过渡带（消除滚动/平移时半截卡片硬切边缘）
        g.fillGradient(x + 1, contentTop, x + w - 1, contentTop + 9, PanelTheme.TOPO_CANVAS_FADE_SOLID, PanelTheme.TOPO_CANVAS_FADE_CLEAR)
        g.fillGradient(x + 1, y + h - 10, x + w - 1, y + h - 1, PanelTheme.TOPO_CANVAS_FADE_CLEAR, PanelTheme.TOPO_CANVAS_FADE_SOLID)

        // 4. 顶置重绘固定蓝图表头条
        drawBlueprintHeaderBar(g, font, x, y, w, tr(graph.canvasHeaderKey), motion.ageSeconds)
    }

    internal fun resolvePreparedTopology(
        graph: PanelTopologyGraphView,
        numCols: Int,
        camera: GraphCamera2D?
    ): CachedLayoutTopology {
        val revision = camera?.visibilityRevision ?: 0
        val prev = cachedTopology
        if (prev != null && prev.graph === graph && prev.columnCount == numCols &&
            prev.camera === camera && prev.visibilityRevision == revision
        ) return prev

        val rawVisible = if (camera != null) {
            graph.nodes.filter { !camera.isNodeHidden(it.nodeId) }
        } else {
            graph.nodes
        }
        val rawVisibleIds = rawVisible.asSequence().map { it.nodeId }.toHashSet()
        val validEdges = graph.edges.filter { it.fromNodeId in rawVisibleIds && it.toNodeId in rawVisibleIds }

        val adjacency = validEdges.filterNot { it.verticalChain }
        val incoming = adjacency.groupBy { it.toNodeId }
        val outgoing = adjacency.groupBy { it.fromNodeId }
        val degree = rawVisible.associate { it.nodeId to (incoming[it.nodeId].orEmpty().size + outgoing[it.nodeId].orEmpty().size) }
        val columnsWithChain = validEdges.asSequence().filter { it.verticalChain }.flatMap { sequenceOf(it.fromNodeId, it.toNodeId) }.toHashSet()
        val byColumn = rawVisible.groupBy { it.columnIndex.coerceIn(0, numCols - 1) }
        val preparedCols = Array(numCols) { col -> byColumn[col].orEmpty().sortedBy { it.rowOrder }.toMutableList() }

        val totalNodesCount = preparedCols.sumOf { it.size }
        if (totalNodesCount > 3 && adjacency.size > 2) {
            val rankMap = HashMap<String, Float>(totalNodesCount * 2)
            fun refreshRanks() {
                for (c in 0 until numCols) {
                    val list = preparedCols[c]
                    val denom = max(1, list.size - 1).toFloat()
                    for ((idx, n) in list.withIndex()) {
                        rankMap[n.nodeId] = idx.toFloat() / denom
                    }
                }
            }
            refreshRanks()

            repeat(3) {
                // 左 -> 右前向扫描
                for (c in 1 until numCols) {
                    if (preparedCols[c].none { it.nodeId in columnsWithChain }) {
                        sortColumnByNeighborBarycenter(preparedCols[c], incoming, rankMap, upstream = true)
                    }
                    refreshRanks()
                }
                // 右 -> 左反向扫描
                for (c in (numCols - 2) downTo 0) {
                    if (preparedCols[c].none { it.nodeId in columnsWithChain }) {
                        sortColumnByNeighborBarycenter(preparedCols[c], outgoing, rankMap, upstream = false)
                    }
                    refreshRanks()
                }
            }
        }

        val immutableCols = Array<List<PanelTopologyNode>>(numCols) { preparedCols[it] }
        val built = CachedLayoutTopology(graph, numCols, camera, revision, immutableCols, validEdges, degree)
        cachedTopology = built
        return built
    }

    private fun sortColumnByNeighborBarycenter(
        colNodes: MutableList<PanelTopologyNode>,
        edges: Map<String, List<PanelTopologyEdge>>,
        rankMap: Map<String, Float>,
        upstream: Boolean
    ) {
        if (colNodes.size <= 2) return
        val barycenters = HashMap<String, Float>(colNodes.size * 2)
        val currentOrder = HashMap<String, Int>(colNodes.size * 2)
        for ((idx, n) in colNodes.withIndex()) {
            currentOrder[n.nodeId] = idx
            var sum = 0f
            var cnt = 0
            for (edge in edges[n.nodeId].orEmpty()) {
                val neighbor = if (upstream) edge.fromNodeId else edge.toNodeId
                val rank = rankMap[neighbor] ?: continue
                sum += rank
                cnt++
            }
            barycenters[n.nodeId] = if (cnt > 0) (sum / cnt) else (idx.toFloat() / max(1, colNodes.size - 1))
        }
        colNodes.sortWith { a, b ->
            val ba = barycenters[a.nodeId] ?: 0f
            val bb = barycenters[b.nodeId] ?: 0f
            val diff = ba - bb
            if (abs(diff) > 1e-4f) {
                if (diff < 0f) -1 else 1
            } else {
                (currentOrder[a.nodeId] ?: 0).compareTo(currentOrder[b.nodeId] ?: 0)
            }
        }
    }

    private fun drawBlueprintCanvas(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int) {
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
        SmoothVectorRenderer.drawSmoothDotGrid(g, x + 12, y + 23, x + w - 6, y + h - 6, 18, 1.0f, PanelTheme.LINE_TOPO_GRID)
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
        val clippedCap = ellipsize(font, headerCaption, max(32, w - 150))
        g.drawString(font, clippedCap, x + 8, y + 7, PanelTheme.TEXT_CAPTION, false)
        val textW = font.width(clippedCap)
        val hatchX = x + textW + 14
        val hatchRightLimit = x + w - 134
        val hatchW = hatchRightLimit - hatchX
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

    private fun drawSchematicNodeSemanticLod(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        zoom: Float,
        degree: Int,
        headerTag: String?,
        line1Raw: String,
        line2Raw: String,
        anchorColor: Int,
        selected: Boolean,
        neighborHighlighted: Boolean,
        hoverAmount: Float,
        statusDotColor: Int
    ) {
        if (h < 12 || w < 22) {
            g.fill(x, y, x + w, y + h, if (selected || neighborHighlighted) anchorColor else statusDotColor)
            return
        }
        val liftY = if (hoverAmount > 0.05f) (-hoverAmount * 1.2f).roundToInt() else 0
        val dy = y + liftY
        val bg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_CARD_HOVER, hoverAmount)
        val border = when {
            selected -> PanelTheme.ACCENT_ORANGE
            neighborHighlighted -> PanelTheme.ACCENT_ORANGE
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
            anchorWidth = min(22, max(6, w - 12)),
            chamferBottomRight = min(4, max(2, h / 5)),
            hatchOffsetShadow = selected || hoverAmount > 0.55f
        )

        val dotR = (2.1f * zoom.coerceIn(0.65f, 1.05f))
        PanelTheme.drawStatusDot(g, (x + w - 5).toFloat(), (dy + min(7, max(4, h / 2))).toFloat(), radius = dotR, color = statusDotColor)

        // 语义缩放（Semantic LOD）：字体尺寸与信息密度随 zoom 自适应平滑过渡，避免缩小时文字溢出挤成乱麻
        if (zoom < 0.52f || h < 18) {
            val scale = zoom.coerceIn(0.45f, 0.72f)
            val availUnscaled = ((w - 14) / scale).roundToInt().coerceAtLeast(16)
            val compactText = if (degree > 1) {
                "${ellipsize(font, line1Raw, max(12, availUnscaled - 18))} ·$degree"
            } else {
                ellipsize(font, line1Raw, availUnscaled)
            }
            val pose = g.pose()
            pose.pushPose()
            try {
                pose.translate((x + 4).toDouble(), (dy + max(2f, (h - 8f * scale) * 0.5f)).toDouble(), 0.0)
                pose.scale(scale, scale, 1f)
                g.drawString(font, compactText, 0, 0, PanelTheme.TEXT_INK, false)
            } finally {
                pose.popPose()
            }
            return
        }

        if (zoom < 0.80f || h < 26) {
            val scale = zoom.coerceIn(0.68f, 0.90f)
            val availUnscaled = ((w - 14) / scale).roundToInt().coerceAtLeast(24)
            val degBadge = if (degree > 1) " [$degree]" else ""
            val badgeW = if (degBadge.isNotEmpty()) font.width(degBadge) else 0
            val titlePart = ellipsize(font, line1Raw, max(16, availUnscaled - badgeW))
            val pose = g.pose()
            pose.pushPose()
            try {
                pose.translate((x + 5).toDouble(), (dy + max(3f, (h - 8f * scale) * 0.5f)).toDouble(), 0.0)
                pose.scale(scale, scale, 1f)
                g.drawString(font, titlePart, 0, 0, PanelTheme.TEXT_INK, false)
                if (degBadge.isNotEmpty()) {
                    g.drawString(font, degBadge, font.width(titlePart), 0, PanelTheme.ACCENT_SKY, false)
                }
            } finally {
                pose.popPose()
            }
            return
        }

        val textScale = min(1.0f, zoom)
        val availUnscaled = ((w - 12) / textScale).roundToInt().coerceAtLeast(24)
        val pose = g.pose()
        pose.pushPose()
        try {
            pose.translate((x + 5).toDouble(), dy.toDouble(), 0.0)
            if (abs(textScale - 1f) > 0.01f) {
                pose.scale(textScale, textScale, 1f)
            }
            if (headerTag != null && h >= 38) {
                g.drawString(font, ellipsize(font, headerTag, availUnscaled - 4), 0, 5, PanelTheme.TEXT_MUTED, false)
                g.drawString(font, ellipsize(font, line1Raw, availUnscaled), 0, 16, PanelTheme.TEXT_INK, false)
                g.drawString(font, ellipsize(font, line2Raw, availUnscaled), 0, 28, PanelTheme.TEXT_CAPTION, false)
            } else {
                val topPad = max(4, ((h / textScale).roundToInt() - 19) / 2)
                g.drawString(font, ellipsize(font, line1Raw, availUnscaled), 0, topPad, PanelTheme.TEXT_INK, false)
                if (h >= 25 && line2Raw.isNotEmpty()) {
                    val subCol = PanelTheme.TEXT_CAPTION
                    g.drawString(font, ellipsize(font, line2Raw, availUnscaled), 0, topPad + 11, subCol, false)
                }
            }
        } finally {
            pose.popPose()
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
