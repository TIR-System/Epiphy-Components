// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.DEFAULT_CUSTOM_CURVE
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.FALLOFF_CUSTOM
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.FALLOFF_CUTOFF
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.FALLOFF_FLAT
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.FALLOFF_LINEAR
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.FALLOFF_SMOOTH
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.evaluateCurvePoints
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.parseCurvePoints
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.Companion.samplePresetToCurvePoints
import dev.epiphy.surface2d.client.panel.studio.StudioPreviewCanvas.InteractiveRegion

import com.mojang.math.Axis
import dev.epiphy.api.panel.StudioPreviewCapability
import dev.epiphy.api.panel.StudioTargetDescriptor
import dev.epiphy.api.panel.StudioTransform2D
import dev.epiphy.client.util.withPose
import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelMotionController
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.ScissorStack
import dev.epiphy.surface2d.client.panel.SmoothVectorRenderer
import dev.epiphy.surface2d.client.panel.tr
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraftforge.registries.ForgeRegistries
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin


/**
 * Studio 预览画布曲线与管线图渲染扩展（从 [StudioPreviewCanvas] 拆出：涵盖 3D 音频衰减曲线图、EOM 仲裁管线图与通用参数摘要）。
 *
 * 已知边界：
 * - 曲线控制点拖拽状态与坐标缓存仍归 [StudioPreviewCanvas] 统一管理，确保绘制坐标与鼠标拖拽命中同源。
 */
internal fun StudioPreviewCanvas.renderAudioCurvePlot(
    g: GuiGraphics,
    font: Font,
    target: StudioTargetDescriptor,
    values: Map<String, Any>,
    mouseX: Int,
    mouseY: Int
) {
    val falloff = ((values["falloff"] as? String) ?: FALLOFF_SMOOTH).lowercase(Locale.ROOT)
    val range = ((values["range"] as? Number)?.toFloat() ?: 32.0f).coerceIn(4.0f, 128.0f)
    val volume = ((values["volume"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.1f, 2.0f)
    val customNodes = if (falloff == FALLOFF_CUSTOM) {
        parseCurvePoints(values["curvePoints"] as? String)
    } else {
        samplePresetToCurvePoints(falloff)
    }
    activeCustomNodes = customNodes

    // 顶部标题与 5 枚直接可点的衰减模式按钮（含 custom）
    g.drawString(
        font,
        "${tr("epiphy_surface2d.studio.preview.curveLabel")} [$falloff · ${range.roundToInt()}b · ${String.format(Locale.ROOT, "%.1fx", volume)}]",
        canvasX + 8,
        canvasY + 6,
        PanelTheme.TEXT_ON_DARK,
        false
    )
    val modes = listOf(FALLOFF_SMOOTH, FALLOFF_LINEAR, FALLOFF_CUTOFF, FALLOFF_FLAT, FALLOFF_CUSTOM)
    var chipX = canvasX + 8
    val chipY = canvasY + 18
    val chipW = max(28, (canvasW - 16 - 12) / 5)
    for (m in modes) {
        val sel = falloff == m
        val hov = mouseX in chipX until (chipX + chipW) && mouseY in chipY until (chipY + 14)
        PanelIndustrialWidgets.drawChamferButton(
            g, font, motion, wipeScratch, "aud.mode.$m", m, chipX, chipY, chipW, 14,
            hovered = hov, primary = sel, accentHighlight = sel
        )
        interactiveRegions.add(InteractiveRegion(chipX, chipY, chipW, 14) {
            viewModel.setParamValue(target.targetId, "falloff", m)
            if (m == FALLOFF_CUSTOM && (values["curvePoints"] as? String).isNullOrBlank()) {
                viewModel.setParamValue(target.targetId, "curvePoints", DEFAULT_CUSTOM_CURVE)
            }
        })
        chipX += chipW + 3
    }

    audioPlotX = canvasX + 32
    audioPlotY = canvasY + 37
    audioPlotW = max(56, canvasW - 42)
    audioPlotH = max(44, canvasH - 80)

    // 绘制 2.0x / 1.0x / 0.0x Y 轴刻度与比例参考网格（X 轴全程恒为 0m .. range m，绝不画误导性截断竖线）
    fun yForValue(v: Float): Int =
        (audioPlotY + audioPlotH - 1f - (v.coerceIn(0f, 2f) / 2.0f) * (audioPlotH - 3f)).roundToInt()

    val yTop = yForValue(2.0f)
    val yMid = yForValue(1.0f)
    val yBot = yForValue(0.0f)
    g.fill(audioPlotX, yMid, audioPlotX + audioPlotW, yMid + 1, PanelTheme.SPARKLINE_GRID)
    g.fill(audioPlotX, yForValue(0.5f), audioPlotX + audioPlotW, yForValue(0.5f) + 1, PanelTheme.LINE_HAIRLINE)
    g.fill(audioPlotX, yForValue(1.5f), audioPlotX + audioPlotW, yForValue(1.5f) + 1, PanelTheme.LINE_HAIRLINE)
    for (q in 1..3) {
        val gx = audioPlotX + (audioPlotW * q / 4)
        g.fill(gx, audioPlotY + 1, gx + 1, audioPlotY + audioPlotH - 1, PanelTheme.LINE_HAIRLINE)
    }
    g.drawString(font, "2.0x", canvasX + 4, yTop - 3, PanelTheme.TEXT_ON_DARK_DIM, false)
    g.drawString(font, "1.0x", canvasX + 4, yMid - 4, PanelTheme.TEXT_ON_DARK_DIM, false)
    g.drawString(font, "0.0x", canvasX + 4, yBot - 6, PanelTheme.TEXT_ON_DARK_DIM, false)

    // 主包络线始终反映 0m..range 的实际倍率曲线（允许自定义后段高增益）
    val n = curveScratch.size
    for (i in 0 until n) {
        val distRatio = i.toDouble() / (n - 1).toDouble()
        val gainFactor = evaluateAudioGain(falloff, customNodes, distRatio)
        curveScratch[i] = gainFactor.toFloat().coerceIn(0f, 2.0f)
    }
    PanelTheme.drawSparklinePlot(g, audioPlotX, audioPlotY, audioPlotW, audioPlotH, curveScratch, n, 2.0f, PanelTheme.ACCENT_ORANGE)

    // 若基础 volume 偏离 1.0x，额外用天蓝色平滑折线展示 volume * curve 有效听感包络
    if (abs(volume - 1.0f) > 0.05f) {
        var prevEffX = audioPlotX.toFloat()
        var prevEffY = yForValue((curveScratch[0] * volume).coerceIn(0f, 2f)).toFloat()
        for (i in 1 until n) {
            val nx = audioPlotX + (i.toFloat() / (n - 1).toFloat()) * (audioPlotW - 1)
            val ny = yForValue((curveScratch[i] * volume).coerceIn(0f, 2f)).toFloat()
            SmoothVectorRenderer.drawSmoothConnector(g, prevEffX, prevEffY, nx, ny, PanelTheme.ACCENT_SKY_BRIGHT, 1.25f, false, false)
            prevEffX = nx; prevEffY = ny
        }
    }

    // 绘制可拖拽的曲线控制点（custom 模式高亮实心节点，其它模式也直接显示节点以支持拖即转自定义）
    for (idx in customNodes.indices) {
        val (d, gain) = customNodes[idx]
        val nx = audioPlotX + (d.coerceIn(0f, 1f) * (audioPlotW - 1)).roundToInt()
        val ny = yForValue(gain)
        val near = hypot((mouseX - nx).toDouble(), (mouseY - ny).toDouble()) <= 7.0
        val active = idx == activeCurvePointIdx || near
        val nodeCol = when {
            active -> PanelTheme.TEXT_ON_DARK
            falloff == FALLOFF_CUSTOM -> PanelTheme.ACCENT_SKY_BRIGHT
            else -> PanelTheme.ACCENT_ORANGE
        }
        SmoothVectorRenderer.drawSmoothDisc(g, nx.toFloat(), ny.toFloat(), if (active) 4.4f else 3.3f, PanelTheme.INK_CONSOLE)
        SmoothVectorRenderer.drawSmoothDisc(g, nx.toFloat(), ny.toFloat(), if (active) 3.2f else 2.3f, nodeCol)
    }

    // 左侧竖轴基础音量手柄（独立于曲线节点，向左突出标示 BASE VOL）
    audioVolHandleX = audioPlotX - 3
    audioVolHandleY = yForValue(volume).coerceIn(audioPlotY + 2, audioPlotY + audioPlotH - 2)
    g.fill(audioPlotX - 5, audioVolHandleY, audioPlotX + 2, audioVolHandleY + 1, PanelTheme.ACCENT_ORANGE)
    SmoothVectorRenderer.drawSmoothDisc(g, audioVolHandleX.toFloat(), audioVolHandleY.toFloat(), 3.3f, PanelTheme.ACCENT_ORANGE)

    // X 轴距离刻度标签（左 0m / 中 50% / 右 range m — 完整反映衰减边界，绝不截断曲线）
    val axisLabelY = audioPlotY + audioPlotH + 3
    g.drawString(font, "0m", audioPlotX, axisLabelY, PanelTheme.TEXT_ON_DARK_DIM, false)
    val midLbl = "${(range * 0.5f).roundToInt()}m"
    g.drawString(font, midLbl, audioPlotX + (audioPlotW - font.width(midLbl)) / 2, axisLabelY, PanelTheme.TEXT_ON_DARK_DIM, false)
    val maxLbl = "${range.roundToInt()}m"
    g.drawString(font, maxLbl, audioPlotX + audioPlotW - font.width(maxLbl), axisLabelY, PanelTheme.ACCENT_SKY_BRIGHT, false)

    // 独立位于 X 轴下方的最大半径横向缩放轨（只缩整体半径标尺，不穿过上方曲线区域）
    audioRangeTrackY = audioPlotY + audioPlotH + 17
    val maxPrefix = tr("epiphy_surface2d.studio.preview.maxRangeAxis")
    g.drawString(font, maxPrefix, canvasX + 4, audioRangeTrackY - 3, PanelTheme.TEXT_ON_DARK_DIM, false)
    val rangeNorm = ((range - 4.0f) / 124.0f).coerceIn(0f, 1f)
    audioRangeHandleX = (audioPlotX + rangeNorm * audioPlotW).roundToInt().coerceIn(audioPlotX + 3, audioPlotX + audioPlotW - 3)
    g.fill(audioPlotX, audioRangeTrackY, audioPlotX + audioPlotW, audioRangeTrackY + 2, PanelTheme.SPARKLINE_GRID)
    g.fill(audioPlotX, audioRangeTrackY, audioRangeHandleX, audioRangeTrackY + 2, PanelTheme.ACCENT_SKY_BRIGHT)
    SmoothVectorRenderer.drawSmoothDisc(g, audioRangeHandleX.toFloat(), (audioRangeTrackY + 1).toFloat(), 4.0f, PanelTheme.ACCENT_SKY_BRIGHT)

    // 鼠标悬停测距读数探针
    if (mouseX in audioPlotX..(audioPlotX + audioPlotW) && mouseY in audioPlotY..(audioPlotY + audioPlotH)) {
        val relX = ((mouseX - audioPlotX).toFloat() / max(1, audioPlotW).toFloat()).coerceIn(0f, 1f)
        val probeDist = relX * range
        val curveFactor = evaluateAudioGain(falloff, customNodes, relX.toDouble()).toFloat()
        val effGain = (volume * curveFactor).coerceIn(0f, 2f)
        val pyCurve = yForValue(curveFactor).coerceIn(audioPlotY, audioPlotY + audioPlotH)
        g.fill(mouseX, audioPlotY, mouseX + 1, audioPlotY + audioPlotH, PanelTheme.STUDIO_ANCHOR_GUIDE_LINE)
        SmoothVectorRenderer.drawSmoothDisc(g, mouseX.toFloat(), pyCurve.toFloat(), 2.6f, PanelTheme.TEXT_ON_DARK)
        val probeTxt = String.format(Locale.ROOT, "%.1fm -> %.0f%% (x%.2f)", probeDist, curveFactor * 100f, effGain)
        val pw = font.width(probeTxt) + 8
        val px = (mouseX + 6).let { if (it + pw > canvasX + canvasW - 4) max(audioPlotX, mouseX - pw - 6) else it }
        g.fill(px, audioPlotY + 2, px + pw, audioPlotY + 13, PanelTheme.INK_CONSOLE)
        g.drawString(font, probeTxt, px + 4, audioPlotY + 4, PanelTheme.TEXT_ON_DARK, false)
    }

    g.drawString(
        font,
        PanelIndustrialWidgets.ellipsize(font, tr("epiphy_surface2d.studio.preview.curveInteractHint"), canvasW - 12),
        canvasX + 6,
        canvasY + canvasH - 11,
        PanelTheme.TEXT_ON_DARK_DIM,
        false
    )
}

private fun StudioPreviewCanvas.evaluateAudioGain(falloff: String, customNodes: List<Pair<Float, Float>>, distRatio: Double): Double = when (falloff) {
    FALLOFF_CUSTOM -> evaluateCurvePoints(customNodes, distRatio)
    FALLOFF_FLAT -> 1.0
    FALLOFF_CUTOFF -> if (distRatio >= 1.0) 0.0 else 1.0
    FALLOFF_SMOOTH -> {
        val t = (1.0 - distRatio).coerceIn(0.0, 1.0)
        t * t * (3.0 - 2.0 * t)
    }
    else -> (1.0 - distRatio).coerceIn(0.0, 1.0)
}

internal fun StudioPreviewCanvas.renderEomPipelineDiagram(
    g: GuiGraphics,
    font: Font,
    target: StudioTargetDescriptor,
    values: Map<String, Any>,
    mouseX: Int,
    mouseY: Int
) {
    g.drawString(font, tr("epiphy_surface2d.studio.preview.eomPipelineTitle"), canvasX + 8, canvasY + 6, PanelTheme.ACCENT_ORANGE, false)
    val boxPadX = canvasX + 10
    val stageW = max(90, canvasW - 20)
    var sy = canvasY + 20

    // Node 1: Target Point
    val pt = (values["targetPoint"] as? String).orEmpty().ifBlank { "minecraft.level_chunk.set_block_state" }
    drawPipelineStageCard(g, font, boxPadX, sy, stageW, 24, tr("epiphy_surface2d.studio.preview.eomStagePoint"), pt, PanelTheme.TECH_NAVY)
    sy += 24
    drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 7)
    sy += 7

    // Node 2: Scope interactive pills
    val scope = ((values["scope"] as? String) ?: "SCOPED").uppercase(Locale.ROOT)
    drawPipelineStageChips(
        g, font, target.targetId, "scope", boxPadX, sy, stageW,
        tr("epiphy_surface2d.studio.preview.eomStageScope"),
        listOf("ISOLATED", "COMPOSABLE", "SCOPED", "GLOBAL"),
        scope, mouseX, mouseY
    )
    sy += 29
    drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 7)
    sy += 7

    // Node 3: Intrusiveness interactive pills
    val intru = ((values["intrusiveness"] as? String) ?: "APPEND").uppercase(Locale.ROOT)
    drawPipelineStageChips(
        g, font, target.targetId, "intrusiveness", boxPadX, sy, stageW,
        tr("epiphy_surface2d.studio.preview.eomStageIntru"),
        listOf("OBSERVE", "APPEND", "WRAP", "REPLACE", "REWIRE"),
        intru, mouseX, mouseY
    )
    sy += 29
    drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 7)
    sy += 7

    // Node 4: Arbitration Priority Weight bar
    val prio = ((values["arbitrationPriority"] as? Number)?.toInt() ?: 100).coerceIn(0, 1000)
    PanelTheme.drawChamferedBox(g, boxPadX, sy, stageW, 24, chamferBottomRight = 4, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
    g.drawString(font, "${tr("epiphy_surface2d.studio.preview.eomStagePrio")}: $prio / 1000", boxPadX + 6, sy + 4, PanelTheme.TEXT_INK, false)
    val barW = stageW - 12
    g.fill(boxPadX + 6, sy + 15, boxPadX + 6 + barW, sy + 19, PanelTheme.PAPER_SUBPANEL)
    g.fill(boxPadX + 6, sy + 15, boxPadX + 6 + (barW * (prio / 1000f)).roundToInt(), sy + 19, PanelTheme.ACCENT_ORANGE)
    sy += 24
    if (sy + 26 <= canvasY + canvasH - 4) {
        drawPipelineArrow(g, boxPadX + stageW / 2, sy, sy + 6)
        sy += 6
        val redir = (values["presetRedirects"] as? String).orEmpty().ifBlank { "(none)" }
        drawPipelineStageCard(g, font, boxPadX, sy, stageW, 22, tr("epiphy_surface2d.studio.preview.eomStageRedirects"), redir, PanelTheme.INK_CONSOLE)
    }
}

private fun StudioPreviewCanvas.drawPipelineStageCard(
    g: GuiGraphics,
    font: Font,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    title: String,
    value: String,
    accent: Int
) {
    PanelTheme.drawChamferedBox(g, x, y, w, h, chamferBottomRight = 4, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
    g.fill(x, y, x + 3, y + h, accent)
    g.drawString(font, PanelIndustrialWidgets.ellipsize(font, title, w - 12), x + 7, y + 3, PanelTheme.TEXT_CAPTION, false)
    g.drawString(font, PanelIndustrialWidgets.ellipsize(font, value, w - 12), x + 7, y + 12, PanelTheme.TEXT_INK, false)
}

private fun StudioPreviewCanvas.drawPipelineStageChips(
    g: GuiGraphics,
    font: Font,
    targetId: String,
    paramId: String,
    x: Int,
    y: Int,
    w: Int,
    title: String,
    options: List<String>,
    selected: String,
    mouseX: Int,
    mouseY: Int
) {
    PanelTheme.drawChamferedBox(g, x, y, w, 29, chamferBottomRight = 4, fillColor = PanelTheme.PAPER_CARD, outlineColor = PanelTheme.LINE_CARD_BORDER)
    g.drawString(font, PanelIndustrialWidgets.ellipsize(font, title, w - 10), x + 6, y + 3, PanelTheme.TEXT_CAPTION, false)
    var cx = x + 6
    val cy = y + 13
    val cw = max(24, (w - 12 - (options.size - 1) * 2) / options.size)
    for (opt in options) {
        val sel = opt == selected
        val hov = mouseX in cx until (cx + cw) && mouseY in cy until (cy + 13)
        val shortLbl = PanelIndustrialWidgets.ellipsize(font, opt.take(4), cw - 4)
        PanelIndustrialWidgets.drawChamferButton(
            g, font, motion, wipeScratch, "eom.$paramId.$opt", shortLbl, cx, cy, cw, 13,
            hovered = hov, primary = sel, accentHighlight = sel
        )
        interactiveRegions.add(InteractiveRegion(cx, cy, cw, 13) {
            viewModel.setParamValue(targetId, paramId, opt)
        })
        cx += cw + 2
    }
}

private fun StudioPreviewCanvas.drawPipelineArrow(g: GuiGraphics, cx: Int, y0: Int, y1: Int) {
    SmoothVectorRenderer.drawSmoothConnector(g, cx.toFloat(), y0.toFloat(), cx.toFloat(), y1.toFloat(), PanelTheme.ACCENT_SKY_BRIGHT, 1.3f, true, false)
}

internal fun StudioPreviewCanvas.renderGenericParameterSummary(
    g: GuiGraphics,
    font: Font,
    target: StudioTargetDescriptor,
    values: Map<String, Any>
) {
    g.drawString(font, target.targetId, canvasX + 10, canvasY + 10, PanelTheme.ACCENT_ORANGE, false)
    var py = canvasY + 26
    for ((k, v) in values.entries.take(8)) {
        g.drawString(font, PanelIndustrialWidgets.ellipsize(font, "$k = $v", canvasW - 20), canvasX + 10, py, PanelTheme.TEXT_ON_DARK_DIM, false)
        py += 13
    }
}

