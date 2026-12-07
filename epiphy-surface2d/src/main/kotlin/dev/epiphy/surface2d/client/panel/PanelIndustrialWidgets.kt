// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import com.mojang.blaze3d.systems.RenderSystem
import dev.epiphy.client.util.withPose
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.PlayerFaceRenderer
import net.minecraft.resources.ResourceLocation
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 控制台与 Studio 创作台共用的工业平行动效控件库、滚动条、下拉选择浮层与分阶段开关场揭幕原语。
 *
 * 设计规范与已知边界：
 * - 所有动效通道均复用 [PanelMotionController]，视觉令牌全部来自 [PanelTheme]，抗锯齿几何全部经 [SmoothVectorRenderer] 绘制；
 * - 所有悬浮弹出层（[PanelDropdownOverlay]）与 Tooltip（[drawIndustrialTooltip]）必须在主画布 `g.flush()` 之后、
 *   抬升至对应 Z 层级渲染，避免底层 3D 物品深度缓冲穿透；
 * - 已知边界：纯无头单测环境下仅应调用数学几何辅助方法（如 [PanelScrollbar.computeThumb]），渲染方法需在客户端渲染线程调用。
 */
internal object PanelIndustrialWidgets {

    fun drawChamferButton(
        g: GuiGraphics,
        font: Font,
        motion: PanelMotionController,
        wipeSpanScratch: FloatArray,
        id: String,
        label: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        hovered: Boolean,
        primary: Boolean,
        accentHighlight: Boolean = false,
        dangerStyle: Boolean = false,
        enabled: Boolean = true
    ) {
        motion.computePassThroughWipe("btn.$id", hovered && enabled, wipeSpanScratch)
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

        if (enabled && pressAmt > 0.08f) {
            val brkCol = PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, pressAmt)
            g.fill(x - 1, y - 1, x + 3, y, brkCol)
            g.fill(x - 1, y - 1, x, y + 3, brkCol)
            g.fill(x + w - 3, y + h, x + w + 1, y + h + 1, brkCol)
            g.fill(x + w, y + h - 3, x + w + 1, y + h + 1, brkCol)
        }

        val clippedLabel = ellipsize(font, label, bw - 8)
        val tx = bx + max(3, (bw - font.width(clippedLabel)) / 2)
        val ty = by + max(2, (bh - 8) / 2)
        if (!enabled || wipeSpan <= 0.015f) {
            g.drawString(font, clippedLabel, tx, ty, baseFg, false)
        } else if (wipeSpan >= 0.985f || baseFg == hoverFg) {
            g.drawString(font, clippedLabel, tx, ty, hoverFg, false)
        } else {
            val wipePxLeft = bx + bw * leftRatio
            val wipePxRight = bx + bw * rightRatio
            var charX = tx
            for (ch in clippedLabel) {
                val s = ch.toString()
                val cw = font.width(s)
                val center = charX + cw * 0.5f
                val chCol = if (center >= wipePxLeft && center <= wipePxRight) hoverFg else baseFg
                g.drawString(font, s, charX, ty, chCol, false)
                charX += cw
            }
        }
    }

    fun drawSnapDropBar(
        g: GuiGraphics,
        barX: Int,
        barY: Int,
        barMaxH: Int,
        snapProgress: Float,
        selected: Boolean,
        hoverColor: Int,
        maxShiftPx: Float = 4f
    ): Int {
        if (selected) {
            g.fill(barX, barY, barX + 3, barY + barMaxH, PanelTheme.ACCENT_ORANGE)
        } else if (snapProgress > 0.02f && barMaxH > 2) {
            val dropH = max(2, (barMaxH * snapProgress).roundToInt())
            g.fill(barX, barY, barX + 3, barY + dropH, hoverColor)
        }
        return (snapProgress * maxShiftPx).roundToInt()
    }

    fun drawAnimatedRectToggle(
        g: GuiGraphics,
        motion: PanelMotionController,
        controlId: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        value: Boolean,
        enabled: Boolean,
        hovered: Boolean
    ) {
        val hv = motion.widgetHover("tg.hv.$controlId", hovered && enabled)
        val prog = motion.toggleProgress(controlId, value)

        val trackBg = when {
            !enabled -> PanelTheme.PAPER_MUTED_BLOCK
            else -> PanelTheme.lerpArgb(PanelTheme.PAPER_MUTED_BLOCK, PanelTheme.ACCENT_ORANGE, prog)
        }
        val borderCol = if (hv > 0.1f) PanelTheme.INK_CONSOLE else PanelTheme.LINE_CARD_BORDER
        PanelTheme.drawChamferedBox(
            g = g,
            x = x,
            y = y,
            w = w,
            h = h,
            chamferBottomRight = 3,
            fillColor = trackBg,
            outlineColor = borderCol
        )

        val pad = 2
        val thumbW = (w - pad * 2) / 2
        val thumbH = h - pad * 2
        val maxShift = (w - pad * 2) - thumbW
        val thumbX = x + pad + (maxShift * prog).roundToInt()
        val thumbCol = PanelTheme.lerpArgb(PanelTheme.PAPER_INPUT, PanelTheme.INK_CONSOLE, prog)
        PanelTheme.drawChamferedBox(g, thumbX, y + pad, thumbW, thumbH, chamferBottomRight = 2, fillColor = thumbCol)
    }

    fun drawPrecisionSlider(
        g: GuiGraphics,
        font: Font,
        motion: PanelMotionController,
        sliderId: String,
        x: Int,
        y: Int,
        w: Int,
        value: Double,
        minVal: Double,
        maxVal: Double,
        dragging: Boolean,
        valueText: String
    ) {
        val span = (maxVal - minVal).coerceAtLeast(1e-6)
        val norm = ((value - minVal) / span).coerceIn(0.0, 1.0)
        val trackH = 6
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
        g.drawString(font, valueText, x + w + 6, y - 1, PanelTheme.TEXT_INK, false)
    }

    fun drawSegmentedCellsBackgroundAndSlide(
        g: GuiGraphics,
        font: Font,
        motion: PanelMotionController,
        controlId: String,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        labels: List<String>,
        selectedIndex: Int,
        enabled: Boolean,
        mouseX: Int,
        mouseY: Int,
        onCellBound: (idx: Int, cx: Int, cy: Int, cw: Int, ch: Int) -> Unit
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

            val overlapPx = (min(slideRight, cx + cw) - max(animSlideX, cx)).coerceAtLeast(0)
            val overlapRatio = (overlapPx.toFloat() / max(1, cw)).coerceIn(0f, 1f)
            val idleFg = PanelTheme.lerpArgb(PanelTheme.TEXT_INK, PanelTheme.ACCENT_ORANGE, hv * 0.8f)
            val fg = PanelTheme.lerpArgb(idleFg, PanelTheme.TEXT_ON_DARK, overlapRatio)

            val txt = ellipsize(font, labels[i], cw - 6)
            val tx = cx + (cw - font.width(txt)) / 2
            val ty = y + (h - 8) / 2
            g.drawString(font, txt, tx, ty, fg, false)
            onCellBound(i, cx, y, cw, h)
        }
    }

    /**
     * 以混合透明安全渲染玩家皮肤头像，解决独立渲染批次下的 `PlayerFaceRenderer` 不随 `setShaderColor` 淡出或残影的问题。
     */
    fun drawPlayerFaceWithAlpha(g: GuiGraphics, skinLoc: ResourceLocation, x: Int, y: Int, size: Int, alpha: Float) {
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0.02f) return
        g.flush()
        RenderSystem.enableBlend()
        RenderSystem.defaultBlendFunc()
        RenderSystem.setShaderColor(1f, 1f, 1f, a)
        try {
            PlayerFaceRenderer.draw(g, skinLoc, x, y, size)
            g.flush()
        } finally {
            RenderSystem.setShaderColor(1f, 1f, 1f, 1f)
        }
    }

    fun drawIndustrialTooltip(
        g: GuiGraphics,
        font: Font,
        screenW: Int,
        screenH: Int,
        topBoundaryY: Int,
        mouseX: Int,
        mouseY: Int,
        text: String,
        fadeAlpha: Float
    ) {
        val rawLines = text.split('\n').filter { it.isNotBlank() }
        if (rawLines.isEmpty()) return
        val wrapped = ArrayList<net.minecraft.util.FormattedCharSequence>()
        for (ln in rawLines) {
            wrapped.addAll(font.split(net.minecraft.network.chat.Component.literal(ln), 236))
        }
        if (wrapped.isEmpty()) return

        val maxLineW = wrapped.maxOf { font.width(it) }
        val boxW = maxLineW + 14
        val boxH = wrapped.size * 11 + 10
        val tx = (mouseX + 10).coerceIn(6, max(6, screenW - boxW - 6))
        val rawTy = if (mouseY <= topBoundaryY) max(topBoundaryY, mouseY + 14) else (mouseY + 12)
        val ty = rawTy.coerceIn(6, max(6, screenH - boxH - 6))

        g.flush()
        g.pose().withPose {
            translate(0.0, 0.0, 450.0)
            PanelTheme.drawChamferedBox(
                g, tx, ty, boxW, boxH,
                chamferBottomRight = 5,
                fillColor = PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, fadeAlpha)
            )
            g.fill(tx, ty, tx + 22, ty + 2, PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, fadeAlpha))
            g.fill(tx + 24, ty, tx + 30, ty + 2, PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, fadeAlpha))
            val txtCol = PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK, fadeAlpha)
            for ((idx, seq) in wrapped.withIndex()) {
                g.drawString(font, seq, tx + 7, ty + 6 + idx * 11, txtCol, false)
            }
            g.flush()
        }
    }

    /**
     * 工业终端分阶段扫掠进退场效果（替代整窗 `setShaderColor` 透视灰化残影）：
     * - 阶段 1 (`0..0.38`)：背景暗角收拢 + 外壳自中心带微缩 (`0.96 -> 1.0`) 亮起定位卡扣；
     * - 阶段 2 (`0.15..1.0`)：通过 [ScissorStack] 从上向下高速展开扫描线揭示面板实体并沿前沿扫过航天橙光刃。
     */
    object IndustrialBootTransition {
        fun computeScissorHeight(sh: Int, openProgress: Float): Int {
            val eased = openProgress.coerceIn(0f, 1f)
            return max(12, (sh * eased).roundToInt())
        }

        fun drawScanLeadingEdge(g: GuiGraphics, sx: Int, sy: Int, sw: Int, revealH: Int, openProgress: Float) {
            if (openProgress >= 0.992f || openProgress <= 0.02f) return
            val edgeY = sy + revealH - 2
            val alpha = (1f - ((openProgress - 0.7f).coerceAtLeast(0f) / 0.3f)).coerceIn(0.15f, 1f)
            g.fill(sx + 2, edgeY, sx + sw - 2, edgeY + 2, PanelTheme.withAlpha(PanelTheme.ACCENT_ORANGE, alpha))
            g.fill(sx + 2, max(sy, edgeY - 4), sx + sw - 2, edgeY, PanelTheme.withAlpha(PanelTheme.ACCENT_SKY_GLOW, alpha * 0.45f))
        }
    }

    /**
     * 可拖拽工业垂直滚动条（支持轨道点击分页、滑块拖拽与鼠标悬停反馈）。
     */
    class PanelScrollbar {
        data class ThumbGeom(
            val trackX: Int,
            val trackY: Int,
            val trackW: Int,
            val trackH: Int,
            val thumbY: Int,
            val thumbH: Int,
            val scrollableSpan: Int
        )

        var dragging: Boolean = false
            private set
        private var dragStartMouseY: Double = 0.0
        private var dragStartScroll: Double = 0.0
        private var lastGeom: ThumbGeom? = null
        private var lastMaxScroll: Double = 0.0

        fun render(
            g: GuiGraphics,
            x: Int,
            y: Int,
            trackH: Int,
            viewportH: Int,
            contentH: Int,
            scrollY: Double,
            mouseX: Int,
            mouseY: Int,
            width: Int = 6
        ) {
            val maxScroll = max(0, contentH - viewportH).toDouble()
            lastMaxScroll = maxScroll
            if (maxScroll <= 1.0 || trackH < 18) {
                lastGeom = null
                return
            }
            val geom = computeThumb(x, y, width, trackH, viewportH, contentH, scrollY)
            lastGeom = geom
            g.fill(geom.trackX, geom.trackY, geom.trackX + geom.trackW, geom.trackY + geom.trackH, PanelTheme.SCROLLBAR_TRACK)
            val hovered = mouseX in (geom.trackX - 2)..(geom.trackX + geom.trackW + 2) &&
                mouseY in geom.thumbY..(geom.thumbY + geom.thumbH)
            val thumbCol = if (dragging || hovered) PanelTheme.SCROLLBAR_THUMB_ACTIVE else PanelTheme.SCROLLBAR_THUMB
            PanelTheme.drawChamferedBox(
                g,
                geom.trackX,
                geom.thumbY,
                geom.trackW,
                geom.thumbH,
                chamferBottomRight = 2,
                fillColor = thumbCol
            )
        }

        fun mouseClicked(mouseX: Double, mouseY: Double, currentScroll: Double, applyScroll: (Double) -> Unit): Boolean {
            val geom = lastGeom ?: return false
            if (mouseX < geom.trackX - 3 || mouseX > geom.trackX + geom.trackW + 3) return false
            if (mouseY < geom.trackY || mouseY > geom.trackY + geom.trackH) return false
            if (mouseY >= geom.thumbY && mouseY <= geom.thumbY + geom.thumbH) {
                dragging = true
                dragStartMouseY = mouseY
                dragStartScroll = currentScroll
                return true
            }
            val ratio = ((mouseY - geom.trackY - geom.thumbH * 0.5) / max(1, geom.scrollableSpan)).coerceIn(0.0, 1.0)
            applyScroll(ratio * lastMaxScroll)
            return true
        }

        fun mouseDragged(mouseY: Double, applyScroll: (Double) -> Unit): Boolean {
            if (!dragging) return false
            val geom = lastGeom ?: return false
            val dy = mouseY - dragStartMouseY
            val deltaRatio = dy / max(1, geom.scrollableSpan).toDouble()
            applyScroll((dragStartScroll + deltaRatio * lastMaxScroll).coerceIn(0.0, lastMaxScroll))
            return true
        }

        fun mouseReleased(): Boolean {
            val was = dragging
            dragging = false
            return was
        }

        companion object {
            fun computeThumb(
                x: Int,
                y: Int,
                w: Int,
                trackH: Int,
                viewportH: Int,
                contentH: Int,
                scrollY: Double
            ): ThumbGeom {
                val safeContent = max(viewportH, contentH)
                val maxScroll = max(1, safeContent - viewportH).toDouble()
                val thumbH = max(16, (trackH * (viewportH.toDouble() / safeContent)).roundToInt()).coerceAtMost(trackH)
                val scrollableSpan = max(1, trackH - thumbH)
                val ratio = (scrollY / maxScroll).coerceIn(0.0, 1.0)
                val thumbY = y + (scrollableSpan * ratio).roundToInt()
                return ThumbGeom(x, y, w, trackH, thumbY, thumbH, scrollableSpan)
            }
        }
    }

    /**
     * 悬浮可滚动下拉选择浮层（供 Studio 全部多选项 Choice 与 PresetRef 复用，取代单向轮转按钮）。
     */
    class PanelDropdownOverlay(
        val anchorX: Int,
        val anchorY: Int,
        val anchorW: Int,
        val options: List<Pair<String, String>>, // (id, displayLabel)
        val selectedId: String,
        val onSelect: (String) -> Unit,
        val onDismiss: () -> Unit
    ) {
        private val scrollbar = PanelScrollbar()
        private var scrollY: Double = 0.0
        private var maxScrollY: Double = 0.0
        private var boxX = 0
        private var boxY = 0
        private var boxW = 160
        private var boxH = 120
        private val rowH = 18

        fun render(
            g: GuiGraphics,
            font: Font,
            motion: PanelMotionController,
            scissorStack: ScissorStack,
            screenW: Int,
            screenH: Int,
            mouseX: Int,
            mouseY: Int
        ) {
            if (options.isEmpty()) return
            boxW = max(anchorW, min(280, max(160, options.maxOf { font.width(it.second) } + 28)))
            val totalH = options.size * rowH + 8
            val maxAvailBelow = max(60, screenH - (anchorY + 20) - 10)
            val maxAvailAbove = max(60, anchorY - 10)
            val openUp = totalH > maxAvailBelow && maxAvailAbove > maxAvailBelow
            val maxAllowedH = min(210, if (openUp) maxAvailAbove else maxAvailBelow)
            boxH = min(totalH, maxAllowedH)
            boxX = anchorX.coerceIn(6, max(6, screenW - boxW - 6))
            boxY = if (openUp) max(6, anchorY - boxH - 2) else min(screenH - boxH - 6, anchorY + 18)

            val viewH = boxH - 8
            val contentH = options.size * rowH
            maxScrollY = max(0, contentH - viewH).toDouble()
            scrollY = scrollY.coerceIn(0.0, maxScrollY)

            g.flush()
            g.pose().withPose {
                translate(0.0, 0.0, 360.0)
                PanelTheme.drawEditorialSheet(
                    g = g,
                    x = boxX,
                    y = boxY,
                    w = boxW,
                    h = boxH,
                    bgColor = PanelTheme.DROPDOWN_BG,
                    borderColor = PanelTheme.INK_CONSOLE,
                    anchorColor = PanelTheme.ACCENT_ORANGE,
                    anchorWidth = 28,
                    chamferBottomRight = 4
                )
                val listX = boxX + 4
                val listY = boxY + 4
                val listW = boxW - (if (maxScrollY > 1.0) 14 else 8)

                scissorStack.pushRect(g, listX, listY, listW, viewH)
                try {
                    var ry = listY - scrollY.roundToInt()
                    for ((idx, opt) in options.withIndex()) {
                        val sel = opt.first == selectedId
                        val hv = mouseX in listX until (listX + listW) &&
                            mouseY in max(listY, ry) until min(listY + viewH, ry + rowH)
                        val snap = motion.widgetSnapHover("dd.$idx", hv)
                        val rowBg = when {
                            sel -> PanelTheme.INK_CONSOLE
                            hv -> PanelTheme.PAPER_CARD_HOVER
                            else -> PanelTheme.PAPER_CARD
                        }
                        val fg = if (sel) PanelTheme.TEXT_ON_DARK else PanelTheme.TEXT_INK
                        g.fill(listX, ry, listX + listW, ry + rowH - 1, rowBg)
                        val shift = drawSnapDropBar(g, listX, ry, rowH - 1, snap, sel, PanelTheme.ACCENT_ORANGE, 3f)
                        g.drawString(font, ellipsize(font, opt.second, listW - 8 - shift), listX + 5 + shift, ry + 5, fg, false)
                        ry += rowH
                    }
                    g.flush()
                } finally {
                    scissorStack.pop(g)
                }

                scrollbar.render(
                    g = g,
                    x = boxX + boxW - 9,
                    y = listY,
                    trackH = viewH,
                    viewportH = viewH,
                    contentH = contentH,
                    scrollY = scrollY,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    width = 5
                )
                g.flush()
            }
        }

        fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
            if (button != 0) {
                onDismiss()
                return true
            }
            if (scrollbar.mouseClicked(mouseX, mouseY, scrollY) { scrollY = it.coerceIn(0.0, maxScrollY) }) {
                return true
            }
            if (mouseX < boxX || mouseX >= boxX + boxW || mouseY < boxY || mouseY >= boxY + boxH) {
                onDismiss()
                return true
            }
            val relY = mouseY - (boxY + 4) + scrollY
            val idx = (relY / rowH).toInt()
            if (idx in options.indices) {
                onSelect(options[idx].first)
                onDismiss()
            }
            return true
        }

        fun mouseDragged(mouseY: Double): Boolean =
            scrollbar.mouseDragged(mouseY) { scrollY = it.coerceIn(0.0, maxScrollY) }

        fun mouseReleased(): Boolean = scrollbar.mouseReleased()

        fun mouseScrolled(delta: Double): Boolean {
            val step = if (delta > 0.0) -rowH.toDouble() * 2.0 else rowH.toDouble() * 2.0
            scrollY = (scrollY + step).coerceIn(0.0, maxScrollY)
            return true
        }
    }

    fun ellipsize(font: Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 8) return ""
        if (font.width(text) <= maxWidth) return text
        val dots = ".."
        val targetW = (maxWidth - font.width(dots)).coerceAtLeast(4)
        return font.plainSubstrByWidth(text, targetW) + dots
    }
}
