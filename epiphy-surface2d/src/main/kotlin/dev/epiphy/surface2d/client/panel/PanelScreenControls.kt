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
 * 控制台共享工业表单控件扩展（从 [EpiphyControlPanelScreen] 拆出：标题/副说明、斜纹分隔条、矩形拨片开关、分段选择器、精密滑块与斜切按钮）。
 *
 * 已知边界：
 * - 所有交互热区与滑块均经 registerHitRegion / registerSliderRegion 受当前 [ScissorStack] 裁剪约束；颜色令牌全部源自 [PanelTheme]。
 */
internal fun EpiphyControlPanelScreen.drawTitleWithSubDesc(
    g: GuiGraphics,
    x: Int,
    y: Int,
    h: Int,
    maxWidth: Int,
    title: String,
    subDesc: String?
) {
    if (subDesc != null) {
        g.drawString(panelFont, ellipsize(title, maxWidth), x, y + 6, PanelTheme.TEXT_INK, false)
        g.drawString(panelFont, ellipsize(subDesc, maxWidth), x, y + 19, PanelTheme.TEXT_CAPTION, false)
    } else {
        g.drawString(panelFont, ellipsize(title, maxWidth), x, y + (h - 8) / 2, PanelTheme.TEXT_INK, false)
    }
}

internal fun EpiphyControlPanelScreen.resolveInlineDesc(labelKey: String, explicitTooltipKey: String?): String? {
    val key = explicitTooltipKey ?: "$labelKey.tooltip"
    val raw = tr(key)
    if (raw == key || raw.isBlank()) return null
    return raw.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
}

internal fun EpiphyControlPanelScreen.renderSectionDividerWithHatch(g: GuiGraphics, x: Int, y: Int, w: Int, title: String) {
    g.fill(x, y + 1, x + 3, y + 10, PanelTheme.INK_CONSOLE)
    g.fill(x + 4, y + 1, x + 6, y + 10, PanelTheme.ACCENT_ORANGE)
    g.drawString(panelFont, title, x + 10, y + 1, PanelTheme.TEXT_INK, false)
    val tw = panelFont.width(title)
    val hx = x + tw + 16
    val hw = (x + w) - hx
    if (hw > 16) {
        PanelTheme.drawDiagonalHatch(
            g = g,
            x = hx,
            y = y + 2,
            w = hw,
            h = 7,
            color = PanelTheme.LINE_HATCH,
            stepPx = 6f,
            thickness = 1.0f,
            phaseOffsetPx = (motion.ageSeconds * 3.8).toFloat()
        )
    }
}

internal fun EpiphyControlPanelScreen.renderAnimatedRectToggle(
    g: GuiGraphics,
    controlId: String,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    value: Boolean,
    enabled: Boolean,
    tooltipKey: String? = null,
    mouseX: Int,
    mouseY: Int,
    onToggle: () -> Unit
) {
    val hovered = enabled && mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h
    PanelIndustrialWidgets.drawAnimatedRectToggle(
        g = g,
        motion = motion,
        controlId = controlId,
        x = x,
        y = y,
        w = w,
        h = h,
        value = value,
        enabled = enabled,
        hovered = hovered
    )
    registerHitRegion(
        EpiphyControlPanelScreen.HitRegion(x, y, w, h, widgetId = "tg.$controlId", tooltipKey = tooltipKey, enabled = enabled, onClick = onToggle)
    )
}

/**
 * 绘制「色条自顶向下落下 + 整行内容右移（200ms Snap）」交互修饰，并返回水平右移像素量。
 */
internal fun EpiphyControlPanelScreen.drawSnapDropBar(
    g: GuiGraphics,
    barX: Int,
    barY: Int,
    barMaxH: Int,
    snapProgress: Float,
    selected: Boolean,
    hoverColor: Int,
    maxShiftPx: Float = 4f
): Int = PanelIndustrialWidgets.drawSnapDropBar(g, barX, barY, barMaxH, snapProgress, selected, hoverColor, maxShiftPx)

internal fun EpiphyControlPanelScreen.renderSegmentedSelector(
    g: GuiGraphics,
    controlId: String,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    labels: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    tooltipKey: String? = null,
    mouseX: Int,
    mouseY: Int,
    onSelect: (Int) -> Unit
) {
    if (labels.isEmpty() || w <= 12) return
    val count = labels.size
    val cellW = w / count
    val clampedIdx = selectedIndex.coerceIn(0, count - 1)

    PanelTheme.drawChamferedBox(
        g = g,
        x = x,
        y = y,
        w = w,
        h = h,
        chamferBottomRight = 4,
        fillColor = PanelTheme.PAPER_INPUT,
        outlineColor = PanelTheme.INK_CONSOLE
    )

    val targetSlideX = (x + clampedIdx * cellW).toFloat()
    val animSlideX = motion.segmentedSlideX(controlId, targetSlideX).roundToInt()
        .coerceIn(x, x + w - cellW)
    val activeCellW = if (clampedIdx == count - 1) (x + w - animSlideX) else cellW
    val rightCut = if (clampedIdx == count - 1) 4 else 0
    PanelTheme.drawChamferedBox(g, animSlideX, y, activeCellW, h, chamferBottomRight = rightCut, fillColor = PanelTheme.INK_CONSOLE)
    // 选中块顶部 2px 雾钢浅蓝精密指示条
    g.fill(animSlideX + 2, y + 1, animSlideX + min(20, max(6, activeCellW - 4)), y + 3, PanelTheme.ACCENT_ORANGE)

    val slideRight = animSlideX + activeCellW
    for (i in 0 until count) {
        val cx = x + i * cellW
        val cw = if (i == count - 1) (x + w - cx) else cellW
        if (i > 0) {
            g.fill(cx, y + 1, cx + 1, y + h - 1, PanelTheme.LINE_CARD_BORDER)
        }
        val hovered = enabled && mouseX >= cx && mouseX < cx + cw && mouseY >= y && mouseY < y + h
        val hv = motion.widgetHover("seg.$controlId.$i", hovered)

        // 按滑块与当前格的实时重叠比例插值文字反白色，告别点击瞬切
        val overlapPx = (min(slideRight, cx + cw) - max(animSlideX, cx)).coerceAtLeast(0)
        val overlapRatio = (overlapPx.toFloat() / max(1, cw)).coerceIn(0f, 1f)
        val idleFg = PanelTheme.lerpArgb(PanelTheme.TEXT_INK, PanelTheme.ACCENT_ORANGE, hv * 0.8f)
        val fg = PanelTheme.lerpArgb(idleFg, PanelTheme.TEXT_ON_DARK, overlapRatio)

        val txt = ellipsize(labels[i], cw - 6)
        val tx = cx + (cw - panelFont.width(txt)) / 2
        val ty = y + (h - 8) / 2
        g.drawString(panelFont, txt, tx, ty, fg, false)

        registerHitRegion(
            EpiphyControlPanelScreen.HitRegion(cx, y, cw, h, widgetId = "seg.$controlId.$i", tooltipKey = tooltipKey, enabled = enabled) {
                onSelect(i)
            }
        )
    }
}

internal fun EpiphyControlPanelScreen.renderPrecisionSlider(
    g: GuiGraphics,
    sliderId: String,
    x: Int,
    y: Int,
    w: Int,
    value: Double,
    minVal: Double,
    maxVal: Double,
    stepVal: Double,
    enabled: Boolean,
    valueText: String,
    tooltipKey: String? = null,
    onValueChange: (Double) -> Unit
) {
    val span = (maxVal - minVal).coerceAtLeast(1e-6)
    val norm = ((value - minVal) / span).coerceIn(0.0, 1.0)
    val trackH = 6
    val dragging = activeDragSliderId == sliderId
    val dragFocus = motion.widgetHover("sl.drag.$sliderId", dragging)

    g.fill(x, y, x + w, y + trackH, PanelTheme.PAPER_SUBPANEL)
    PanelTheme.drawOutline(g, x, y, w, trackH, PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, dragFocus * 0.7f))
    val fillW = (w * norm).roundToInt()
    if (fillW > 0) {
        val fillCol = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, dragFocus)
        g.fill(x, y, x + fillW, y + trackH, fillCol)
    }

    val knobW = if (dragFocus > 0.25f) 6 else 5
    val knobX = (x + fillW - knobW / 2).coerceIn(x, x + w - knobW)
    val knobCol = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, dragFocus * 0.55f)
    PanelTheme.drawChamferedBox(g, knobX, y - 3, knobW, trackH + 6, chamferBottomRight = 2, fillColor = knobCol)
    g.drawString(panelFont, valueText, x + w + 6, y - 1, PanelTheme.TEXT_INK, false)

    val applyNorm: (Double) -> Unit = { n ->
        val raw = minVal + n * span
        val snapped = if (stepVal > 0.0) {
            (kotlin.math.round((raw - minVal) / stepVal) * stepVal + minVal).coerceIn(minVal, maxVal)
        } else {
            raw.coerceIn(minVal, maxVal)
        }
        onValueChange(snapped)
    }

    registerSliderRegion(EpiphyControlPanelScreen.DragSliderRegion(sliderId, x, y - 5, w, trackH + 10, enabled, applyNorm))
    if (tooltipKey != null) {
        registerHitRegion(EpiphyControlPanelScreen.HitRegion(x, y - 5, w + 46, trackH + 10, tooltipKey = tooltipKey, enabled = enabled) {})
    }
}

internal fun EpiphyControlPanelScreen.drawInteractiveChamferButton(
    g: GuiGraphics,
    id: String,
    label: String,
    x: Int,
    y: Int,
    w: Int,
    h: Int,
    mouseX: Int,
    mouseY: Int,
    primary: Boolean,
    accentHighlight: Boolean = false,
    dangerStyle: Boolean = false,
    enabled: Boolean = true,
    tooltipKey: String? = null,
    onClick: () -> Unit
) {
    val visibleHit = scissorStack.clipRectToActive(x, y, w, h, clipScratch)
    val hovered = enabled && visibleHit &&
        mouseX >= clipScratch[0] && mouseX < clipScratch[0] + clipScratch[2] &&
        mouseY >= clipScratch[1] && mouseY < clipScratch[1] + clipScratch[3]

    motion.computePassThroughWipe("btn.$id", hovered, wipeSpanScratch)
    val leftRatio = wipeSpanScratch[0]
    val rightRatio = wipeSpanScratch[1]
    val wipeSpan = (rightRatio - leftRatio).coerceIn(0f, 1f)

    val pressAmt = motion.widgetPress("btn.$id")
    val pressInset = if (pressAmt > 0.20f) 1 else 0

    val baseBg = when {
        !enabled -> PanelTheme.PAPER_MUTED_BLOCK
        accentHighlight -> PanelTheme.ACCENT_ORANGE
        dangerStyle -> PanelTheme.PAPER_SUBPANEL
        primary -> PanelTheme.INK_CONSOLE
        else -> PanelTheme.PAPER_SUBPANEL
    }
    val wipeBg = when {
        !enabled -> PanelTheme.PAPER_MUTED_BLOCK
        accentHighlight -> PanelTheme.INK_CONSOLE
        dangerStyle -> PanelTheme.STATE_DANGER
        primary -> PanelTheme.ACCENT_ORANGE
        else -> PanelTheme.ACCENT_ORANGE
    }
    val baseFg = when {
        !enabled -> PanelTheme.TEXT_MUTED
        accentHighlight || primary -> PanelTheme.TEXT_ON_DARK
        dangerStyle -> PanelTheme.STATE_DANGER
        else -> PanelTheme.TEXT_INK
    }
    val hoverFg = if (!enabled) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_ON_DARK

    val borderCol = when {
        pressAmt > 0.08f -> PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, 0.35f + 0.65f * pressAmt)
        !primary && !accentHighlight && wipeSpan < 0.35f -> PanelTheme.LINE_CARD_BORDER
        else -> PanelTheme.TRANSPARENT
    }
    val chamfer = min(5, max(3, h / 4))
    val bx = x + pressInset
    val by = y + pressInset
    val bw = max(4, w - pressInset * 2)
    val bh = max(4, h - pressInset * 2)

    // 1. 静态底座斜切几何体
    PanelTheme.drawChamferedBox(
        g = g,
        x = bx,
        y = by,
        w = bw,
        h = bh,
        chamferBottomRight = chamfer,
        fillColor = baseBg,
        outlineColor = borderCol
    )

    // 2. 穿出式擦入/退场填充 + 前沿航天橙扫描光刃 + 3 道深度扫描细纹（纯几何，零 scissor）
    if (enabled && wipeSpan > 0.012f) {
        val wipeFill = if (pressAmt > 0.15f) PanelTheme.lerpArgb(wipeBg, PanelTheme.INK_CONSOLE, 0.20f) else wipeBg
        SmoothVectorRenderer.drawSmoothChamferedPassThroughWipe(
            g,
            bx.toFloat(),
            by.toFloat(),
            bw.toFloat(),
            bh.toFloat(),
            chamfer.toFloat(),
            leftRatio,
            rightRatio,
            wipeFill,
            PanelTheme.ACCENT_ORANGE,
            PanelTheme.withAlpha(PanelTheme.PAPER_CARD_SPECULAR, 0.40f)
        )
    }

    // 3. 按下瞬间四角精密定位微卡扣反馈（180ms 弹性收敛）
    if (enabled && pressAmt > 0.08f) {
        val brkCol = PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, pressAmt)
        g.fill(x - 1, y - 1, x + 3, y, brkCol)
        g.fill(x - 1, y - 1, x, y + 3, brkCol)
        g.fill(x + w - 3, y + h, x + w + 1, y + h + 1, brkCol)
        g.fill(x + w, y + h - 3, x + w + 1, y + h + 1, brkCol)
    }

    // 4. 逐字符跨界反白绘制：色带覆盖区间内使用反白亮色，未覆盖区间保持原色高对比度
    val tx = bx + max(3, (bw - panelFont.width(label)) / 2)
    val ty = by + max(2, (bh - 8) / 2)
    if (!enabled || wipeSpan <= 0.015f) {
        g.drawString(panelFont, label, tx, ty, baseFg, false)
    } else if (wipeSpan >= 0.985f || baseFg == hoverFg) {
        g.drawString(panelFont, label, tx, ty, hoverFg, false)
    } else {
        val wipePxLeft = bx + bw * leftRatio
        val wipePxRight = bx + bw * rightRatio
        var charX = tx
        for (ch in label) {
            val s = ch.toString()
            val cw = panelFont.width(s)
            val center = charX + cw * 0.5f
            val chCol = if (center >= wipePxLeft && center <= wipePxRight) hoverFg else baseFg
            g.drawString(panelFont, s, charX, ty, chCol, false)
            charX += cw
        }
    }

    registerHitRegion(
        EpiphyControlPanelScreen.HitRegion(x, y, w, h, widgetId = "btn.$id", tooltipKey = tooltipKey, enabled = enabled, onClick = onClick)
    )
}

// =========================================================================
// 底部操作条、熔断保护降级卡、浮动提示与本地预览投射
// =========================================================================

