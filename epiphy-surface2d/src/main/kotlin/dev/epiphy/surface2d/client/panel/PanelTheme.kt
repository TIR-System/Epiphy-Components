// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexFormat
import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.PanelMetricTone
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.renderer.GameRenderer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Epiphy 控制面板集中式视觉令牌与瑞士工程印刷 ×《星空》NASA 朋克（NASA-Punk）几何原语。
 *
 * 设计规范与已知边界：
 * - 平面构成秩序：采用暖灰白月表羊皮纸底板、纯白模块化纸页、左上 `3px` 粗黑锚点横杠、单一碳素墨黑控制台顶栏、
 *   右下 `45°` 斜切几何块、`45°` 斜向剖面纹理条（`////////`）与连体分段控件；
 * - 色板约束：严禁使用《明日方舟：终末地》的高饱和明黄色系；主界面收敛为单一主强调色「国际宇航橙（Aerospace Orange）」与碳素墨黑，
 *   顶栏下方辅以 `2px` 群星组织风格四段遥测细色带，深空航蓝仅作拓扑连线，深红仅作危险与异常提示；
 * - 已知边界：全包所有 8 位 ARGB 颜色常量统一收口在本对象中；矢量几何原语在写入 `Tesselator` 前先调用 `guiGraphics.flush()`，仅限客户端渲染线程调用。
 */
object PanelTheme {

    // --- 屏幕遮罩与主体纸张层级（NASA Lunar Parchment & Instrument Alabaster） ---
    const val BG_SCREEN_SCRIM: Int = 0xAA101216.toInt()
    const val PAPER_CANVAS: Int = 0xFFF2F0EB.toInt()
    const val PAPER_SUBPANEL: Int = 0xFFEAE7DF.toInt()
    const val PAPER_CARD: Int = 0xFFFAF9F6.toInt()
    const val PAPER_CARD_HOVER: Int = 0xFFFFFFFF.toInt()
    const val PAPER_INPUT: Int = 0xFFFFFFFF.toInt()
    const val PAPER_MUTED_BLOCK: Int = 0xFFE4E0D7.toInt()
    const val PAPER_FOOTER: Int = 0xFFECE9E1.toInt()
    const val PAPER_TOPO_CANVAS: Int = 0xFFEDEAE2.toInt()

    // --- 碳素墨黑顶栏与实体控件块（Carbon Console Ink） ---
    const val INK_CONSOLE: Int = 0xFF16181D.toInt()
    const val INK_CONSOLE_HOVER: Int = 0xFF262A33.toInt()
    const val INK_CONSOLE_SUBTLE: Int = 0xFF2F3440.toInt()

    // --- 线条、分割线与底纹刻度 ---
    const val LINE_SHELL_OUTER: Int = 0xFF16181D.toInt()
    const val LINE_CARD_BORDER: Int = 0xFFD6D2C8.toInt()
    const val LINE_HAIRLINE: Int = 0xFFE2DED4.toInt()
    const val LINE_STRONG: Int = 0xFF16181D.toInt()
    const val LINE_HATCH: Int = 0xFFC9C4B8.toInt()
    const val LINE_ORBITAL_ARC: Int = 0x68DAD5C9
    const val LINE_TOPO_GRID: Int = 0x80DCD8CE.toInt()
    const val TRANSPARENT: Int = 0x00000000

    // --- 字体层级（高对比纸面印刷油墨 + 深底反白） ---
    const val TEXT_INK: Int = 0xFF16181D.toInt()
    const val TEXT_BODY: Int = 0xFF3E424B.toInt()
    const val TEXT_CAPTION: Int = 0xFF6E727B.toInt()
    const val TEXT_MUTED: Int = 0xFF94979F.toInt()
    const val TEXT_ON_DARK: Int = 0xFFF7F6F2.toInt()
    const val TEXT_ON_DARK_DIM: Int = 0xFFA2A7B2.toInt()

    // --- 单一主强调色：NASA 国际宇航橙（International Aerospace Orange） ---
    const val ACCENT_ORANGE: Int = 0xFFD65A31.toInt()
    const val ACCENT_ORANGE_HOVER: Int = 0xFFE26940.toInt()
    const val ACCENT_ORANGE_SOFT: Int = 0x26D65A31

    // --- 《星空（Starfield）》群星组织 4 段式宇航遥测细横带色值 ---
    const val RIBBON_CRIMSON: Int = 0xFFC84B31.toInt()
    const val RIBBON_OCHRE: Int = 0xFFD97D3A.toInt()
    const val RIBBON_SAND_GOLD: Int = 0xFFC99A49.toInt()
    const val RIBBON_DEEP_NAVY: Int = 0xFF2E5B88.toInt()

    // --- 克制的功能语义色（仅用于拓扑连线、稳态圆点与危险警示） ---
    const val TECH_NAVY: Int = 0xFF2E5B88.toInt()
    const val TECH_NAVY_SOFT: Int = 0x222E5B88
    const val STATE_OK: Int = 0xFF367A59.toInt()
    const val STATE_OK_SOFT: Int = 0x22367A59
    const val STATE_WARN: Int = 0xFFC7772E.toInt()
    const val STATE_WARN_SOFT: Int = 0x24C7772E
    const val STATE_DANGER: Int = 0xFFB83A3A.toInt()
    const val STATE_DANGER_SOFT: Int = 0x24B83A3A

    // --- 布局栅格常量 ---
    const val TOP_BAR_HEIGHT: Int = 34
    const val RIBBON_HEIGHT: Int = 2
    const val FOOTER_HEIGHT: Int = 34
    const val OUTER_PAD: Int = 14
    const val CARD_GAP: Int = 10

    fun withAlpha(argb: Int, alphaMultiplier: Float): Int {
        val baseA = (argb ushr 24) and 0xFF
        val effBase = if (baseA == 0) 0xFF else baseA
        val outA = (effBase * alphaMultiplier.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (outA shl 24) or (argb and 0xFFFFFF)
    }

    fun rgb24(argb: Int): Int = argb and 0xFFFFFF

    fun lerpArgb(fromArgb: Int, toArgb: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val a0 = (fromArgb ushr 24) and 0xFF
        val r0 = (fromArgb ushr 16) and 0xFF
        val g0 = (fromArgb ushr 8) and 0xFF
        val b0 = fromArgb and 0xFF

        val a1 = (toArgb ushr 24) and 0xFF
        val r1 = (toArgb ushr 16) and 0xFF
        val g1 = (toArgb ushr 8) and 0xFF
        val b1 = toArgb and 0xFF

        val a = (a0 + (a1 - a0) * k).roundToInt().coerceIn(0, 255)
        val r = (r0 + (r1 - r0) * k).roundToInt().coerceIn(0, 255)
        val g = (g0 + (g1 - g0) * k).roundToInt().coerceIn(0, 255)
        val b = (b0 + (b1 - b0) * k).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun toneColor(tone: PanelMetricTone): Int = when (tone) {
        PanelMetricTone.NEUTRAL -> TEXT_BODY
        PanelMetricTone.ACCENT_CYAN -> TECH_NAVY
        PanelMetricTone.HEALTHY_MINT -> STATE_OK
        PanelMetricTone.WARNING_AMBER -> ACCENT_ORANGE
        PanelMetricTone.FAULT_CRIMSON -> STATE_DANGER
    }

    fun modeIndicatorColor(mode: BusOperatingMode): Int = when (mode) {
        BusOperatingMode.GOVERNED_CORE_BUS -> ACCENT_ORANGE
        BusOperatingMode.PASSTHROUGH_CORE_LITE -> TECH_NAVY
        BusOperatingMode.FAULT_QUARANTINED -> STATE_DANGER
    }

    /**
     * 绘制 1px 细实线矩形框。
     */
    fun drawOutline(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, color: Int) {
        if (w <= 1 || h <= 1) return
        g.fill(x, y, x + w, y + 1, color)
        g.fill(x, y + h - 1, x + w, y + h, color)
        g.fill(x, y + 1, x + 1, y + h - 1, color)
        g.fill(x + w - 1, y + 1, x + w, y + h - 1, color)
    }

    /**
     * 绘制右下角 `45°` 斜切（可选左上角同步斜切）的实心几何块，用于顶栏活跃页签、主操作按钮、编号标签与关闭键。
     */
    fun drawChamferedBox(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        chamferBottomRight: Int = 6,
        fillColor: Int,
        chamferTopLeft: Int = 0
    ) {
        if (w <= 1 || h <= 1) return
        val cbr = chamferBottomRight.coerceIn(0, min(w, h) - 1)
        val ctl = chamferTopLeft.coerceIn(0, min(w, h) - 1)
        if (cbr == 0 && ctl == 0) {
            g.fill(x, y, x + w, y + h, fillColor)
            return
        }
        val midTop = y + ctl
        val midBottom = y + h - cbr
        if (ctl > 0) {
            for (row in 0 until ctl) {
                val leftInset = ctl - row
                g.fill(x + leftInset, y + row, x + w, y + row + 1, fillColor)
            }
        }
        if (midBottom > midTop) {
            g.fill(x, midTop, x + w, midBottom, fillColor)
        }
        if (cbr > 0) {
            for (row in 0 until cbr) {
                val py = midBottom + row
                if (py >= y && py < y + h) {
                    val rightInset = row + 1
                    val leftInset = if (py < midTop) (ctl - (py - y)).coerceAtLeast(0) else 0
                    if (w - rightInset > leftInset) {
                        g.fill(x + leftInset, py, x + w - rightInset, py + 1, fillColor)
                    }
                }
            }
        }
    }

    /**
     * 绘制左上带 `3px` 碳素墨黑重锚横杠的瑞士印刷纸页卡片（吸收参考图 6 的顶锚结构，可选右侧/底侧斜向剖面阴影）。
     */
    fun drawEditorialSheet(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        bgColor: Int = PAPER_CARD,
        borderColor: Int = LINE_CARD_BORDER,
        anchorColor: Int = INK_CONSOLE,
        anchorWidth: Int = 34,
        hatchOffsetShadow: Boolean = false
    ) {
        if (w <= 4 || h <= 4) return
        if (hatchOffsetShadow) {
            drawDiagonalHatch(g, x + 4, y + h, w - 2, 4, LINE_HATCH, stepPx = 6f)
            drawDiagonalHatch(g, x + w, y + 4, 4, h, LINE_HATCH, stepPx = 6f)
        }
        g.fill(x, y, x + w, y + h, bgColor)
        drawOutline(g, x, y, w, h, borderColor)
        if (anchorWidth > 0) {
            val aw = min(anchorWidth, w)
            g.fill(x, y, x + aw, y + 3, anchorColor)
        }
    }

    /**
     * 绘制顶栏正下方的《星空》群星组织 4 段式宇航遥测细色带。
     */
    fun drawConstellationRibbon(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int = RIBBON_HEIGHT) {
        if (w <= 4 || h <= 0) return
        val s1 = w / 4
        val s2 = (w * 2) / 4
        val s3 = (w * 3) / 4
        g.fill(x, y, x + s1, y + h, RIBBON_CRIMSON)
        g.fill(x + s1, y, x + s2, y + h, RIBBON_OCHRE)
        g.fill(x + s2, y, x + s3, y + h, RIBBON_SAND_GOLD)
        g.fill(x + s3, y, x + w, y + h, RIBBON_DEEP_NAVY)
    }

    /**
     * 绘制编号索引黑标（如 `No.01`、`No.02`，右下微斜切），返回占用宽度。
     */
    fun drawNumberTag(
        g: GuiGraphics,
        font: Font,
        label: String,
        x: Int,
        y: Int,
        bgColor: Int = INK_CONSOLE,
        fgColor: Int = TEXT_ON_DARK
    ): Int {
        val tw = font.width(label)
        val boxW = tw + 10
        val boxH = 13
        drawChamferedBox(g, x, y, boxW, boxH, chamferBottomRight = 3, fillColor = bgColor)
        g.drawString(font, label, x + 5, y + 3, fgColor, false)
        return boxW
    }

    /**
     * 绘制 `45°` 平行斜向剖面线纹理条（`////////`，用于分节标题右侧填充或工程纸页边缘修饰）。
     */
    fun drawDiagonalHatch(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        color: Int = LINE_HATCH,
        stepPx: Float = 6.5f,
        thickness: Float = 1.0f
    ) {
        if (w <= 3 || h <= 2) return
        val a = ((color ushr 24) and 0xFF) / 255f
        if (a <= 0.004f) return
        val r = ((color ushr 16) and 0xFF) / 255f
        val gr = ((color ushr 8) and 0xFF) / 255f
        val b = (color and 0xFF) / 255f

        g.flush()
        val pose = g.pose().last().pose()
        RenderSystem.enableBlend()
        RenderSystem.defaultBlendFunc()
        RenderSystem.setShader(GameRenderer::getPositionColorShader)
        val tesselator = Tesselator.getInstance()
        val buf = tesselator.builder
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR)

        val minX = x.toFloat()
        val maxX = (x + w).toFloat()
        val minY = y.toFloat()
        val maxY = (y + h).toFloat()
        val span = w.toFloat() + h.toFloat()
        val halfT = (thickness * 0.5f).coerceAtLeast(0.45f)
        var offset = -h.toFloat()
        while (offset <= span) {
            // 直线 X(t) = minX + offset + (maxY - Y)，即从左下向右上 45° 斜切：x - minX + (y - minY) = offset + h
            val xBottom = minX + offset
            val xTop = minX + offset + h.toFloat()
            // 裁剪到 [minX, maxX] x [minY, maxY]
            var t0 = 0f
            var t1 = 1f
            val dx = xTop - xBottom
            if (dx > 0.001f) {
                t0 = max(t0, (minX - xBottom) / dx)
                t1 = min(t1, (maxX - xBottom) / dx)
            }
            if (t1 > t0) {
                val px0 = xBottom + dx * t0
                val py0 = maxY - h.toFloat() * t0
                val px1 = xBottom + dx * t1
                val py1 = maxY - h.toFloat() * t1
                emitQuadSegment(buf, pose, px0, py0, px1, py1, halfT, r, gr, b, a)
            }
            offset += stepPx.coerceAtLeast(3f)
        }
        tesselator.end()
    }

    /**
     * 在主画布底层绘制极低对比度的《星空》NASA 星图轨道等高圆弧与十字校准微标（克制衬底，不抢夺前景文字）。
     */
    fun drawOrbitalBackdrop(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        driftSeconds: Double
    ) {
        if (w < 80 || h < 60) return
        val a = ((LINE_ORBITAL_ARC ushr 24) and 0xFF) / 255f
        val r = ((LINE_ORBITAL_ARC ushr 16) and 0xFF) / 255f
        val gr = ((LINE_ORBITAL_ARC ushr 8) and 0xFF) / 255f
        val b = (LINE_ORBITAL_ARC and 0xFF) / 255f

        g.flush()
        val pose = g.pose().last().pose()
        RenderSystem.enableBlend()
        RenderSystem.defaultBlendFunc()
        RenderSystem.setShader(GameRenderer::getPositionColorShader)
        val tesselator = Tesselator.getInstance()
        val buf = tesselator.builder
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR)

        val cx = x + w * 0.82f
        val cy = y + h * 0.24f
        val phase = (driftSeconds * 0.035).toFloat()
        val radii = floatArrayOf(78f, 128f, 186f, 252f)
        val minX = x.toFloat() + 2f
        val maxX = (x + w).toFloat() - 2f
        val minY = y.toFloat() + 2f
        val maxY = (y + h).toFloat() - 2f

        for ((ri, rad) in radii.withIndex()) {
            val segs = 36
            val startAng = (PI * 0.42).toFloat() + phase * (if (ri % 2 == 0) 1f else -0.7f)
            val endAng = (PI * 1.48).toFloat() + phase * (if (ri % 2 == 0) 1f else -0.7f)
            var prevX = cx + cos(startAng) * rad
            var prevY = cy + sin(startAng) * rad
            for (s in 1..segs) {
                val ang = startAng + (endAng - startAng) * (s.toFloat() / segs.toFloat())
                val curX = cx + cos(ang) * rad
                val curY = cy + sin(ang) * rad
                // 跳过小段制造星图虚线断口
                if (ri % 2 == 0 || s % 5 != 0) {
                    if (prevX in minX..maxX && prevY in minY..maxY && curX in minX..maxX && curY in minY..maxY) {
                        emitQuadSegment(buf, pose, prevX, prevY, curX, curY, 0.48f, r, gr, b, a)
                    }
                }
                prevX = curX
                prevY = curY
            }
        }
        tesselator.end()

        // 稀疏十字星图参考锚点
        val step = 64
        var gy = y + 32
        while (gy < y + h - 16) {
            var gx = x + 36
            while (gx < x + w - 16) {
                g.fill(gx - 2, gy, gx + 3, gy + 1, LINE_ORBITAL_ARC)
                g.fill(gx, gy - 2, gx + 1, gy + 3, LINE_ORBITAL_ARC)
                gx += step
            }
            gy += step
        }
    }

    /**
     * 绘制任意两点间的抗锯齿矢量实线或虚线，可选终点实心三角箭头（供拓扑连线图复用）。
     */
    fun drawVectorConnector(
        g: GuiGraphics,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        color: Int,
        thickness: Float = 1.3f,
        dashed: Boolean = false,
        arrowAtEnd: Boolean = false
    ) {
        val len = hypot(x1 - x0, y1 - y0)
        if (len < 1f) return
        val a = ((color ushr 24) and 0xFF) / 255f
        if (a <= 0.004f) return
        val r = ((color ushr 16) and 0xFF) / 255f
        val gr = ((color ushr 8) and 0xFF) / 255f
        val b = (color and 0xFF) / 255f

        g.flush()
        val pose = g.pose().last().pose()
        RenderSystem.enableBlend()
        RenderSystem.defaultBlendFunc()
        RenderSystem.setShader(GameRenderer::getPositionColorShader)
        val tesselator = Tesselator.getInstance()
        val buf = tesselator.builder
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR)

        val ux = (x1 - x0) / len
        val uy = (y1 - y0) / len
        val lineEnd = if (arrowAtEnd && len > 6f) len - 4.5f else len
        val halfT = (thickness * 0.5f).coerceAtLeast(0.55f)

        if (!dashed) {
            emitQuadSegment(buf, pose, x0, y0, x0 + ux * lineEnd, y0 + uy * lineEnd, halfT, r, gr, b, a)
        } else {
            val dashLen = 4.5f
            val gapLen = 3.5f
            var d = 0f
            while (d < lineEnd) {
                val dEnd = min(lineEnd, d + dashLen)
                emitQuadSegment(
                    buf,
                    pose,
                    x0 + ux * d,
                    y0 + uy * d,
                    x0 + ux * dEnd,
                    y0 + uy * dEnd,
                    halfT,
                    r,
                    gr,
                    b,
                    a
                )
                d += dashLen + gapLen
            }
        }

        if (arrowAtEnd && len >= 6f) {
            val tipX = x1
            val tipY = y1
            val baseLen = 5.2f
            val halfWing = 2.8f
            val bx = tipX - ux * baseLen
            val by = tipY - uy * baseLen
            val nx = -uy
            val ny = ux
            // 用退化四顶点表示实心三角形箭头
            buf.vertex(pose, tipX, tipY, 0f).color(r, gr, b, a).endVertex()
            buf.vertex(pose, bx + nx * halfWing, by + ny * halfWing, 0f).color(r, gr, b, a).endVertex()
            buf.vertex(pose, bx - nx * halfWing, by - ny * halfWing, 0f).color(r, gr, b, a).endVertex()
            buf.vertex(pose, tipX, tipY, 0f).color(r, gr, b, a).endVertex()
        }

        tesselator.end()
    }

    private fun emitQuadSegment(
        buf: com.mojang.blaze3d.vertex.BufferBuilder,
        pose: org.joml.Matrix4f,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        halfThickness: Float,
        r: Float,
        g: Float,
        b: Float,
        a: Float
    ) {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = hypot(dx, dy)
        if (len < 0.05f) return
        val nx = (-dy / len) * halfThickness
        val ny = (dx / len) * halfThickness
        buf.vertex(pose, x0 + nx, y0 + ny, 0f).color(r, g, b, a).endVertex()
        buf.vertex(pose, x0 - nx, y0 - ny, 0f).color(r, g, b, a).endVertex()
        buf.vertex(pose, x1 - nx, y1 - ny, 0f).color(r, g, b, a).endVertex()
        buf.vertex(pose, x1 + nx, y1 + ny, 0f).color(r, g, b, a).endVertex()
    }
}
