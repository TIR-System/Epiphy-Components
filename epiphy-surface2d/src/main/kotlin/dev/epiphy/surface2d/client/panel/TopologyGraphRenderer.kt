// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.objectmodel.inspect.EomInspectionSnapshot
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal fun tr(key: String, vararg args: Any): String =
    BusMessages.ui(key, *args).string

/**
 * EOM 受管注入链与 Mixin 宿主共存关系的可视化节点拓扑图绘制器。
 *
 * 工作机制与已知边界：
 * 1. 读取纯 Java [EomInspectionSnapshot.TargetPointReport] 与公开 `IMixinConfig` 采集的 [ControlPanelViewModel.MixinTargetTopology]，
 *    将枯燥扁平的方法/类名表转化为带正交路由折线、方向三角箭头、实时信号流微点、淘汰虚线分支与共享门禁槽联动的工程原理图；
 * 2. 图内所有节点均支持鼠标悬停插值与点击选中回调，配合底部详情检视栏查看完整类方法签名或直接切换 `EomFastGate` 槽位；
 * 3. 已知边界：单张宿主图最多同屏展开前 3 个阶段 B 节点或前 4 个共存 Mixin 来源节点，超出部分在列表与详情栏中完整保留以维持画布留白可读性。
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

    private val KNOWN_TARGET_TITLE_KEYS: Map<String, String> = mapOf(
        "minecraft.container_screen.render_slot_head" to "epiphy_surface2d.panel.topo.tp.slotHead",
        "minecraft.container_screen.render_slot_return" to "epiphy_surface2d.panel.topo.tp.slotReturn",
        "minecraft.gui_graphics.inner_blit_plain" to "epiphy_surface2d.panel.topo.tp.blitPlain",
        "minecraft.gui_graphics.inner_blit_tinted" to "epiphy_surface2d.panel.topo.tp.blitTinted",
        "minecraft.item_renderer.base_model" to "epiphy_surface2d.panel.topo.tp.itemBaseModel",
        "minecraft.item_renderer.pose_and_parts" to "epiphy_surface2d.panel.topo.tp.itemPoseParts",
        "minecraft.sound_engine.play_hook" to "epiphy_surface2d.panel.topo.tp.soundPlayHook"
    )

    fun friendlyTargetTitle(targetPoint: String): String {
        val key = KNOWN_TARGET_TITLE_KEYS[targetPoint]
        if (key != null) {
            return tr(key)
        }
        val parts = targetPoint.split('.', '/', ':').filter { it.isNotBlank() }
        return if (parts.size >= 2) {
            "${parts[parts.size - 2]} · ${parts.last()}"
        } else {
            targetPoint
        }
    }

    fun shortTechnicalSubtitle(targetPoint: String): String {
        val trimmed = targetPoint.removePrefix("minecraft.")
        return if (trimmed.length <= 28) trimmed else "${trimmed.take(26)}.."
    }

    fun friendlyOwnerLabel(ownerId: String): String = when (ownerId) {
        "epiphy" -> tr("epiphy_surface2d.panel.module.coreShort")
        "epiphy_surface2d" -> tr("epiphy_surface2d.panel.module.s2dShort")
        "epiphy_fx3d" -> tr("epiphy_surface2d.panel.module.fx3dShort")
        "epiphy_audio" -> tr("epiphy_surface2d.panel.module.audioShort")
        else -> ownerId
    }

    fun friendlyIntrusivenessLabel(raw: String): String = when (raw.uppercase()) {
        "OBSERVE" -> tr("epiphy_surface2d.panel.topo.intrusiveness.observe")
        "WRAP" -> tr("epiphy_surface2d.panel.topo.intrusiveness.wrap")
        "MODIFY" -> tr("epiphy_surface2d.panel.topo.intrusiveness.modify")
        "REPLACE" -> tr("epiphy_surface2d.panel.topo.intrusiveness.replace")
        else -> raw
    }

    /**
     * 绘制 EOM 受管目标点的四级可视化拓扑连线图：
     * `[宿主注入点] ━━▶ [阶段 A 准入裁决] ━━▶ [阶段 B 拓扑节点链] ━━▶ [FastGate 门禁槽]`。
     */
    fun renderEomChainDiagram(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int,
        report: EomInspectionSnapshot.TargetPointReport,
        selectedUnitId: String?,
        sharedSlotCounter: (Int) -> Int,
        motion: PanelMotionController,
        readOnlyLocked: Boolean,
        onSelectNode: (String) -> Unit,
        onToggleSlot: (Int, Boolean) -> Unit,
        outTargets: MutableList<GraphClickTarget>
    ) {
        drawBlueprintCanvas(g, font, x, y, w, h, tr("epiphy_surface2d.panel.topo.canvasHeaderEom"))
        if (w < 180 || h < 90) return

        val admitted = report.admittedNodes()
        val rejected = report.rejectedNodes()
        val selectedNode = admitted.firstOrNull { it.unitId() == selectedUnitId } ?: admitted.firstOrNull()

        val innerX = x + 10
        val innerY = y + 22
        val innerW = w - 20
        val innerH = h - 30

        val compact3Col = innerW < 340
        val numCols = if (compact3Col) 3 else 4
        val gapX = if (compact3Col) 16 else max(14, min(28, (innerW - 260) / 3))
        val colW = ((innerW - gapX * (numCols - 1)) / numCols).coerceAtLeast(52)

        val col0X = innerX
        val col1X = if (compact3Col) -1 else (innerX + colW + gapX)
        val colNodeX = if (compact3Col) (innerX + colW + gapX) else (innerX + (colW + gapX) * 2)
        val colGateX = innerX + (colW + gapX) * (numCols - 1)

        val centerY = innerY + innerH / 2

        // 1. 宿主注入点源节点（左列）
        val hostBoxH = 44
        val hostBoxY = (centerY - hostBoxH / 2).coerceAtLeast(innerY + 2)
        val hostTitle = ellipsize(font, friendlyTargetTitle(report.targetPoint()), colW - 10)
        val hostMethodHint = selectedNode?.let {
            val shortMixin = it.mixinClassName().substringAfterLast('.').substringAfterLast('$')
            ellipsize(font, "$shortMixin#${it.methodName()}", colW - 10)
        } ?: ellipsize(font, shortTechnicalSubtitle(report.targetPoint()), colW - 10)

        drawSchematicNode(
            g = g,
            font = font,
            x = col0X,
            y = hostBoxY,
            w = colW,
            h = hostBoxH,
            headerTag = tr("epiphy_surface2d.panel.topo.stageHost"),
            line1 = hostTitle,
            line2 = hostMethodHint,
            anchorColor = PanelTheme.INK_CONSOLE,
            selected = false,
            hoverAmount = 0f,
            statusDotColor = PanelTheme.INK_CONSOLE
        )

        var upstreamPortX = (col0X + colW).toFloat()
        var upstreamPortY = (hostBoxY + hostBoxH / 2).toFloat()

        // 2. 阶段 A 准入裁决节点（宽屏第 2 列）
        if (!compact3Col && col1X > 0) {
            val gateABoxH = 42
            val gateABoxY = (if (rejected.isNotEmpty()) centerY - 26 else centerY - gateABoxH / 2).coerceAtLeast(innerY + 2)
            val passSummary = tr("epiphy_surface2d.panel.topo.stageAPassCount", admitted.size, rejected.size)
            val epochSummary = tr("epiphy_surface2d.panel.topo.stageAEpoch", report.epoch())

            val anyActive = admitted.any { it.slotActive() && !it.isFaultTripped }
            drawOrthogonalConnectorWithPulse(
                g = g,
                x0 = upstreamPortX,
                y0 = upstreamPortY,
                x1 = col1X.toFloat(),
                y1 = (gateABoxY + gateABoxH / 2).toFloat(),
                color = if (anyActive) PanelTheme.INK_CONSOLE else PanelTheme.TEXT_MUTED,
                dashed = !anyActive,
                animatePulse = anyActive,
                ageSeconds = motion.ageSeconds
            )

            drawSchematicNode(
                g = g,
                font = font,
                x = col1X,
                y = gateABoxY,
                w = colW,
                h = gateABoxH,
                headerTag = tr("epiphy_surface2d.panel.topo.stageATitle"),
                line1 = ellipsize(font, passSummary, colW - 10),
                line2 = ellipsize(font, epochSummary, colW - 10),
                anchorColor = PanelTheme.TECH_NAVY,
                selected = false,
                hoverAmount = 0f,
                statusDotColor = if (rejected.isEmpty()) PanelTheme.STATE_OK else PanelTheme.STATE_WARN
            )

            // 阶段 A 淘汰虚线分支（若存在被淘汰节点）
            if (rejected.isNotEmpty() && gateABoxY + gateABoxH + 34 <= y + h - 4) {
                val rejY = gateABoxY + gateABoxH + 10
                val rejH = 26
                val firstRej = rejected.first()
                drawOrthogonalConnectorWithPulse(
                    g = g,
                    x0 = (col1X + colW / 2).toFloat(),
                    y0 = (gateABoxY + gateABoxH).toFloat(),
                    x1 = (col1X + colW / 2).toFloat(),
                    y1 = rejY.toFloat(),
                    color = PanelTheme.STATE_DANGER,
                    dashed = true,
                    animatePulse = false,
                    ageSeconds = motion.ageSeconds
                )
                PanelTheme.drawEditorialSheet(
                    g = g,
                    x = col1X,
                    y = rejY,
                    w = colW,
                    h = rejH,
                    bgColor = PanelTheme.PAPER_CARD,
                    borderColor = PanelTheme.STATE_DANGER,
                    anchorColor = PanelTheme.STATE_DANGER,
                    anchorWidth = 18
                )
                g.drawString(
                    font,
                    ellipsize(font, tr("epiphy_surface2d.panel.topo.rejectedBadge", rejected.size), colW - 8),
                    col1X + 4,
                    rejY + 5,
                    PanelTheme.STATE_DANGER,
                    false
                )
                g.drawString(
                    font,
                    ellipsize(font, firstRej.reasonCode(), colW - 8),
                    col1X + 4,
                    rejY + 15,
                    PanelTheme.TEXT_CAPTION,
                    false
                )
            }

            upstreamPortX = (col1X + colW).toFloat()
            upstreamPortY = (gateABoxY + gateABoxH / 2).toFloat()
        }

        // 3. 阶段 B 拓扑执行链节点（可点击选中，支持串联依赖边）
        val visibleNodes = admitted.take(3)
        val nodeBoxH = if (visibleNodes.size <= 1) 44 else 34
        val nodeGapY = 8
        val totalNodesH = max(1, visibleNodes.size) * nodeBoxH + max(0, visibleNodes.size - 1) * nodeGapY
        val startNodeY = (centerY - totalNodesH / 2).coerceAtLeast(innerY + 2)

        if (visibleNodes.isEmpty()) {
            drawSchematicNode(
                g = g,
                font = font,
                x = colNodeX,
                y = startNodeY,
                w = colW,
                h = 40,
                headerTag = tr("epiphy_surface2d.panel.topo.stageBTitle"),
                line1 = ellipsize(font, tr("epiphy_surface2d.panel.topo.noAdmitted"), colW - 10),
                line2 = "-",
                anchorColor = PanelTheme.TEXT_MUTED,
                selected = false,
                hoverAmount = 0f,
                statusDotColor = PanelTheme.TEXT_MUTED
            )
        } else {
            var prevNodeBottomY = -1f
            for ((idx, node) in visibleNodes.withIndex()) {
                val ny = startNodeY + idx * (nodeBoxH + nodeGapY)
                val isSel = node.unitId() == selectedNode?.unitId()
                val hovered = mouseX >= colNodeX && mouseX < colNodeX + colW && mouseY >= ny && mouseY < ny + nodeBoxH
                val hv = motion.widgetHover("topo.node.${node.unitId()}", hovered)
                val nodeTripped = node.isFaultTripped
                val nodeActive = node.slotActive() && !nodeTripped

                // 从阶段 A 扇出连线到每个阶段 B 节点
                drawOrthogonalConnectorWithPulse(
                    g = g,
                    x0 = upstreamPortX,
                    y0 = upstreamPortY,
                    x1 = colNodeX.toFloat(),
                    y1 = (ny + nodeBoxH / 2).toFloat(),
                    color = when {
                        nodeTripped -> PanelTheme.STATE_DANGER
                        nodeActive && isSel -> PanelTheme.ACCENT_ORANGE
                        nodeActive -> PanelTheme.INK_CONSOLE
                        else -> PanelTheme.TEXT_MUTED
                    },
                    dashed = !nodeActive,
                    animatePulse = nodeActive,
                    ageSeconds = motion.ageSeconds + idx * 0.25
                )

                // 若同链存在前后顺序，绘制纵向拓扑顺序箭头 #1 -> #2
                if (prevNodeBottomY > 0f) {
                    PanelTheme.drawVectorConnector(
                        g = g,
                        x0 = (colNodeX + colW / 2).toFloat(),
                        y0 = prevNodeBottomY,
                        x1 = (colNodeX + colW / 2).toFloat(),
                        y1 = ny.toFloat(),
                        color = PanelTheme.TECH_NAVY,
                        thickness = 1.1f,
                        dashed = false,
                        arrowAtEnd = true
                    )
                }
                prevNodeBottomY = (ny + nodeBoxH).toFloat()

                val shortUnit = node.unitId().substringAfterLast('/').substringAfterLast(':')
                val orderNum = idx + 1
                val line1 = ellipsize(font, "#$orderNum $shortUnit", colW - 10)
                val line2 = ellipsize(
                    font,
                    "${friendlyOwnerLabel(node.owner())} · ${friendlyIntrusivenessLabel(node.intrusiveness())}",
                    colW - 10
                )
                val dotCol = when {
                    nodeTripped -> PanelTheme.STATE_DANGER
                    node.slotActive() -> PanelTheme.STATE_OK
                    else -> PanelTheme.TEXT_MUTED
                }

                drawSchematicNode(
                    g = g,
                    font = font,
                    x = colNodeX,
                    y = ny,
                    w = colW,
                    h = nodeBoxH,
                    headerTag = if (nodeBoxH >= 42) tr("epiphy_surface2d.panel.topo.stageBTitle") else null,
                    line1 = line1,
                    line2 = line2,
                    anchorColor = if (isSel) PanelTheme.ACCENT_ORANGE else PanelTheme.INK_CONSOLE,
                    selected = isSel,
                    hoverAmount = hv,
                    statusDotColor = dotCol
                )

                val tooltip = "${node.unitId()}\nMixin: ${node.mixinClassName()}#${node.methodName()}"
                outTargets.add(
                    GraphClickTarget(colNodeX, ny, colW, nodeBoxH, tooltip) {
                        motion.triggerWidgetPress("topo.node.${node.unitId()}")
                        onSelectNode(node.unitId())
                    }
                )
            }
        }

        // 4. 右列：EomFastGate 硬件整数槽与共享门禁联动提示
        val distinctSlots: List<Int> = visibleNodes.map { it.fastGateSlotId() }.filter { it > 0 }.distinct()
        val gateBoxH = 44
        val gateStartY = (centerY - (max(1, distinctSlots.size) * gateBoxH + max(0, distinctSlots.size - 1) * 8) / 2)
            .coerceAtLeast(innerY + 2)

        for ((sIdx, slotId) in distinctSlots.withIndex()) {
            val gy = gateStartY + sIdx * (gateBoxH + 8)
            val repNode = visibleNodes.first { it.fastGateSlotId() == slotId }
            val slotActive = repNode.slotActive()
            val slotTripped = repNode.isFaultTripped
            val hovered = mouseX >= colGateX && mouseX < colGateX + colW && mouseY >= gy && mouseY < gy + gateBoxH
            val hv = motion.widgetHover("topo.slot.$slotId", hovered)

            // 将所有绑定到该槽位的阶段 B 节点连接到门禁槽
            for (n in visibleNodes.filter { it.fastGateSlotId() == slotId }) {
                val nIdx = visibleNodes.indexOf(n)
                val nyCenter = (startNodeY + nIdx * (nodeBoxH + nodeGapY) + nodeBoxH / 2).toFloat()
                drawOrthogonalConnectorWithPulse(
                    g = g,
                    x0 = (colNodeX + colW).toFloat(),
                    y0 = nyCenter,
                    x1 = colGateX.toFloat(),
                    y1 = (gy + gateBoxH / 2).toFloat(),
                    color = when {
                        slotTripped -> PanelTheme.STATE_DANGER
                        slotActive -> PanelTheme.ACCENT_ORANGE
                        else -> PanelTheme.TEXT_MUTED
                    },
                    dashed = !slotActive || slotTripped,
                    animatePulse = slotActive && !slotTripped,
                    ageSeconds = motion.ageSeconds + 0.4
                )
            }

            val stateLabel = when {
                slotTripped -> tr("epiphy_surface2d.panel.topo.slotState.tripped")
                slotActive -> tr("epiphy_surface2d.panel.topo.slotState.active")
                else -> tr("epiphy_surface2d.panel.topo.slotState.bypassed")
            }
            val faultInfo = tr(
                "epiphy_surface2d.panel.topo.slotFaults",
                repNode.faultCount(),
                repNode.faultThreshold()
            )
            val anchorCol = when {
                slotTripped -> PanelTheme.STATE_DANGER
                slotActive -> PanelTheme.STATE_OK
                else -> PanelTheme.TEXT_MUTED
            }

            drawSchematicNode(
                g = g,
                font = font,
                x = colGateX,
                y = gy,
                w = colW,
                h = gateBoxH,
                headerTag = tr("epiphy_surface2d.panel.topo.gateSlotHeader", slotId),
                line1 = ellipsize(font, stateLabel, colW - 10),
                line2 = ellipsize(font, faultInfo, colW - 10),
                anchorColor = anchorCol,
                selected = repNode.unitId() == selectedNode?.unitId(),
                hoverAmount = hv,
                statusDotColor = anchorCol
            )

            if (!readOnlyLocked) {
                val clickHint = tr("epiphy_surface2d.panel.topo.clickToToggleSlot", slotId)
                outTargets.add(
                    GraphClickTarget(colGateX, gy, colW, gateBoxH, clickHint) {
                        motion.triggerWidgetPress("topo.slot.$slotId")
                        onToggleSlot(slotId, slotActive)
                    }
                )
            }

            // 共享槽位联动分支提示（如 slot_before 与 slot_after 共用同一门禁槽）
            val sharedTotal = sharedSlotCounter(slotId)
            if (sharedTotal > 1 && gy + gateBoxH + 26 <= y + h - 4) {
                val shareY = gy + gateBoxH + 7
                PanelTheme.drawVectorConnector(
                    g = g,
                    x0 = (colGateX + colW / 2).toFloat(),
                    y0 = (gy + gateBoxH).toFloat(),
                    x1 = (colGateX + colW / 2).toFloat(),
                    y1 = shareY.toFloat(),
                    color = PanelTheme.TECH_NAVY,
                    thickness = 1.0f,
                    dashed = true,
                    arrowAtEnd = false
                )
                g.fill(colGateX, shareY, colGateX + colW, shareY + 15, PanelTheme.PAPER_CARD)
                PanelTheme.drawOutline(g, colGateX, shareY, colW, 15, PanelTheme.TECH_NAVY)
                g.drawString(
                    font,
                    ellipsize(font, tr("epiphy_surface2d.panel.topo.sharedHooks", sharedTotal), colW - 8),
                    colGateX + 4,
                    shareY + 4,
                    PanelTheme.TECH_NAVY,
                    false
                )
            }
        }
    }

    /**
     * 绘制宿主类上的多模组 Mixin 织入汇流与优先级执行顺序拓扑图：
     * `[各模组 Mixin 配置源] ━━(汇流)━━▶ [宿主目标类] ━━▶ [优先级合入顺序链]`。
     */
    fun renderMixinCoexistenceDiagram(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int,
        target: ControlPanelViewModel.MixinTargetTopology,
        selectedIndex: Int,
        motion: PanelMotionController,
        onSelectIndex: (Int) -> Unit,
        outTargets: MutableList<GraphClickTarget>
    ) {
        drawBlueprintCanvas(g, font, x, y, w, h, tr("epiphy_surface2d.panel.topo.canvasHeaderMixin"))
        if (w < 180 || h < 90) return

        val innerX = x + 10
        val innerY = y + 22
        val innerW = w - 20
        val innerH = h - 28

        val gapX = max(16, (innerW - 240) / 2)
        val colW = ((innerW - gapX * 2) / 3).coerceAtLeast(56)
        val colSrcX = innerX
        val colHostX = innerX + colW + gapX
        val colOrderX = innerX + (colW + gapX) * 2

        val centerY = innerY + innerH / 2
        val entries = target.appliedMixins
        val visible = entries.take(4)
        val srcBoxH = if (visible.size <= 2) 34 else 26
        val srcGap = 6
        val totalSrcH = max(1, visible.size) * srcBoxH + max(0, visible.size - 1) * srcGap
        val startSrcY = (centerY - totalSrcH / 2).coerceAtLeast(innerY + 2)

        // 中心宿主目标类枢纽节点
        val hostH = 46
        val hostY = (centerY - hostH / 2).coerceAtLeast(innerY + 2)
        val pkgShort = target.targetClassName.substringBeforeLast('.', "")
        drawSchematicNode(
            g = g,
            font = font,
            x = colHostX,
            y = hostY,
            w = colW,
            h = hostH,
            headerTag = tr("epiphy_surface2d.panel.topo.mixinHostHeader"),
            line1 = ellipsize(font, target.shortClassName, colW - 10),
            line2 = ellipsize(font, pkgShort, colW - 10),
            anchorColor = if (target.targetsProtectedCorePkg) PanelTheme.STATE_DANGER else PanelTheme.INK_CONSOLE,
            selected = false,
            hoverAmount = 0f,
            statusDotColor = if (target.touchesEpiphy) PanelTheme.ACCENT_ORANGE else PanelTheme.TECH_NAVY
        )

        // 左列：各来源 Mixin 配置文件节点 -> 汇流至中心宿主类
        for ((idx, entry) in visible.withIndex()) {
            val sy = startSrcY + idx * (srcBoxH + srcGap)
            val isSel = idx == selectedIndex
            val hovered = mouseX >= colSrcX && mouseX < colSrcX + colW && mouseY >= sy && mouseY < sy + srcBoxH
            val hv = motion.widgetHover("topo.mx.$idx.${entry.configName}", hovered)
            val linkColor = when {
                target.targetsProtectedCorePkg && !entry.isEpiphyOwned -> PanelTheme.STATE_DANGER
                entry.isEpiphyOwned -> PanelTheme.ACCENT_ORANGE
                else -> PanelTheme.TECH_NAVY
            }

            drawOrthogonalConnectorWithPulse(
                g = g,
                x0 = (colSrcX + colW).toFloat(),
                y0 = (sy + srcBoxH / 2).toFloat(),
                x1 = colHostX.toFloat(),
                y1 = (hostY + hostH / 2).toFloat(),
                color = linkColor,
                dashed = false,
                animatePulse = entry.isEpiphyOwned || isSel,
                ageSeconds = motion.ageSeconds + idx * 0.2
            )

            val shortMixinCls = entry.mixinClassName.substringAfterLast('.')
            drawSchematicNode(
                g = g,
                font = font,
                x = colSrcX,
                y = sy,
                w = colW,
                h = srcBoxH,
                headerTag = null,
                line1 = ellipsize(font, entry.configName.removeSuffix(".json"), colW - 10),
                line2 = ellipsize(font, shortMixinCls, colW - 10),
                anchorColor = linkColor,
                selected = isSel,
                hoverAmount = hv,
                statusDotColor = linkColor
            )

            outTargets.add(
                GraphClickTarget(colSrcX, sy, colW, srcBoxH, "${entry.configName}\n${entry.mixinClassName}") {
                    motion.triggerWidgetPress("topo.mx.$idx.${entry.configName}")
                    onSelectIndex(idx)
                }
            )
        }

        // 右列：合入优先级与共存摘要节点
        val summaryH = 48
        val summaryY = (centerY - summaryH / 2).coerceAtLeast(innerY + 2)
        val ownCount = entries.count { it.isEpiphyOwned }
        val extCount = entries.size - ownCount
        drawOrthogonalConnectorWithPulse(
            g = g,
            x0 = (colHostX + colW).toFloat(),
            y0 = (hostY + hostH / 2).toFloat(),
            x1 = colOrderX.toFloat(),
            y1 = (summaryY + summaryH / 2).toFloat(),
            color = PanelTheme.INK_CONSOLE,
            dashed = false,
            animatePulse = true,
            ageSeconds = motion.ageSeconds + 0.35
        )
        val selEntry = entries.getOrNull(selectedIndex) ?: entries.firstOrNull()
        val prioLine = if (selEntry != null) {
            tr("epiphy_surface2d.panel.topo.mixinPriorityValue", selEntry.priority)
        } else {
            "-"
        }
        drawSchematicNode(
            g = g,
            font = font,
            x = colOrderX,
            y = summaryY,
            w = colW,
            h = summaryH,
            headerTag = tr("epiphy_surface2d.panel.topo.mixinMergeHeader"),
            line1 = ellipsize(font, tr("epiphy_surface2d.panel.topo.mixinCoexistRatio", ownCount, extCount), colW - 10),
            line2 = ellipsize(font, prioLine, colW - 10),
            anchorColor = if (extCount > 0 && ownCount > 0) PanelTheme.TECH_NAVY else PanelTheme.STATE_OK,
            selected = false,
            hoverAmount = 0f,
            statusDotColor = if (target.targetsProtectedCorePkg && extCount > 0) PanelTheme.STATE_DANGER else PanelTheme.STATE_OK
        )
    }

    private fun drawBlueprintCanvas(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        headerCaption: String
    ) {
        g.fill(x, y, x + w, y + h, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.LINE_CARD_BORDER)
        g.fill(x, y, x + min(42, w), y + 3, PanelTheme.INK_CONSOLE)

        // 图纸细网格点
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

        // 顶部小标题栏与右侧斜向剖面装饰条
        g.drawString(font, headerCaption, x + 8, y + 6, PanelTheme.TEXT_CAPTION, false)
        val textW = font.width(headerCaption)
        val hatchX = x + textW + 16
        val hatchW = (x + w - 8) - hatchX
        if (hatchW > 24) {
            PanelTheme.drawDiagonalHatch(g, hatchX, y + 7, hatchW, 6, PanelTheme.LINE_HATCH, stepPx = 6f)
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
            anchorWidth = min(24, w - 4),
            hatchOffsetShadow = selected
        )
        if (selected) {
            g.fill(x + 1, y + 1, x + w - 1, y + 2, PanelTheme.ACCENT_ORANGE)
        }

        g.fill(x + w - 7, y + 5, x + w - 3, y + 9, statusDotColor)

        if (headerTag != null && h >= 40) {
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
        val ix0 = x0.roundToInt()
        val iy0 = y0.roundToInt()
        g.fill(ix0 - 1, iy0 - 1, ix0 + 2, iy0 + 2, color)

        if (abs(y1 - y0) <= 2.5f || abs(x1 - x0) <= 8f) {
            PanelTheme.drawVectorConnector(g, x0, y0, x1, y1, color, thickness = 1.25f, dashed = dashed, arrowAtEnd = true)
            if (animatePulse && !dashed) {
                val t = ((ageSeconds * 0.75) % 1.0).toFloat()
                val px = (x0 + (x1 - x0) * t).roundToInt()
                val py = (y0 + (y1 - y0) * t).roundToInt()
                g.fill(px - 2, py - 2, px + 2, py + 2, PanelTheme.ACCENT_ORANGE)
            }
            return
        }

        val midX = (x0 + x1) * 0.5f
        PanelTheme.drawVectorConnector(g, x0, y0, midX, y0, color, thickness = 1.25f, dashed = dashed, arrowAtEnd = false)
        PanelTheme.drawVectorConnector(g, midX, y0, midX, y1, color, thickness = 1.25f, dashed = dashed, arrowAtEnd = false)
        PanelTheme.drawVectorConnector(g, midX, y1, x1, y1, color, thickness = 1.25f, dashed = dashed, arrowAtEnd = true)

        if (animatePulse && !dashed) {
            val l1 = hypot(midX - x0, 0f)
            val l2 = abs(y1 - y0)
            val l3 = hypot(x1 - midX, 0f)
            val total = (l1 + l2 + l3).coerceAtLeast(1f)
            val d = (((ageSeconds * 0.72) % 1.0).toFloat()) * total
            val (px, py) = when {
                d <= l1 -> (x0 + (midX - x0) * (d / max(1f, l1))) to y0
                d <= l1 + l2 -> midX to (y0 + (y1 - y0) * ((d - l1) / max(1f, l2)))
                else -> (midX + (x1 - midX) * ((d - l1 - l2) / max(1f, l3))) to y1
            }
            val ipx = px.roundToInt()
            val ipy = py.roundToInt()
            g.fill(ipx - 2, ipy - 2, ipx + 2, ipy + 2, PanelTheme.ACCENT_ORANGE)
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
