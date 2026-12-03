// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.PanelMetricTone
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Epiphy 通用 GUI 基座集中式视觉令牌：融合「终末地（Endfield）精密工业模切层次」与「《星空（Starfield）》NASA 朋克宇航色板」。
 *
 * 设计规范与已知边界：
 * - 材质与构成：采用双层工业钨钢外框、微凹冷暖钛铝渐变底槽（`TRAY_GRADIENT_TOP -> BOTTOM`）、带顶白高光切面与柔和底投影的
 *   右下 `45°` 抗锯齿斜切铝塑卡片、双段式工业顶锚铭牌（`━━━━━ ▪`）以及动态平流的 `45°` 工业斜纹警戒带；
 * - 抗锯齿原语：所有斜切角块、描边、状态圆点、天体测绘仪背景环与拓扑箭头统一委托纯 Java 17 [SmoothVectorRenderer] 进行屏幕亚像素羽化绘制；
 * - 色板红线：严禁使用终末地高饱和明黄色系；全界面收敛为单一主强调色「国际宇航橙（`#D65A31`）」配深碳钨钢（`#16181D`），辅以群星四色细遥测带；
 * - 已知边界：全包所有 8 位 ARGB 色值统一收口在本对象中，仅限客户端渲染线程调用。
 */
object PanelTheme {

    // --- 遮罩、工业底槽与多层卡片材质（Layered Titanium Tray & Modular Alabaster Plate） ---
    const val BG_SCREEN_SCRIM: Int = 0xB40E1015.toInt()
    const val TRAY_GRADIENT_TOP: Int = 0xFFECEAE2.toInt()
    const val TRAY_GRADIENT_BOTTOM: Int = 0xFFE0DDD3.toInt()
    const val PAPER_CANVAS: Int = 0xFFE8E5DC.toInt()
    const val PAPER_SUBPANEL: Int = 0xFFDFDCD2.toInt()
    const val PAPER_CARD: Int = 0xFFFAF9F5.toInt()
    const val PAPER_CARD_HOVER: Int = 0xFFFFFFFF.toInt()
    const val PAPER_CARD_SPECULAR: Int = 0xFFFFFFFF.toInt()
    const val PAPER_CARD_SHADOW: Int = 0x1616181D
    const val PAPER_INPUT: Int = 0xFFFFFFFF.toInt()
    const val PAPER_MUTED_BLOCK: Int = 0xFFDAD6CA.toInt()
    const val PAPER_FOOTER: Int = 0xFFE6E3DA.toInt()
    const val PAPER_TOPO_CANVAS: Int = 0xFFEAE7DE.toInt()

    // --- 深碳钨钢控制台与工业框架（Tungsten Console Ink） ---
    const val INK_CONSOLE: Int = 0xFF16181D.toInt()
    const val INK_CONSOLE_HOVER: Int = 0xFF252932.toInt()
    const val INK_CONSOLE_TICK: Int = 0xFF323744.toInt()

    // --- 工业模切边线、分度网格与星轨衬底 ---
    const val LINE_SHELL_OUTER: Int = 0xFF16181D.toInt()
    const val LINE_SHELL_INNER: Int = 0xFFC8C3B6.toInt()
    const val LINE_CARD_BORDER: Int = 0xFFC9C4B7.toInt()
    const val LINE_HAIRLINE: Int = 0xFFDDD9CE.toInt()
    const val LINE_HATCH: Int = 0xFFBEB9AC.toInt()
    const val LINE_ASTROLABE_MAIN: Int = 0x426E7078
    const val LINE_ASTROLABE_ACCENT: Int = 0x48D65A31
    const val LINE_TOPO_GRID: Int = 0x6EBDB8AA
    const val TRANSPARENT: Int = 0x00000000

    // --- 字体油墨层级 ---
    const val TEXT_INK: Int = 0xFF15171C.toInt()
    const val TEXT_BODY: Int = 0xFF3A3E47.toInt()
    const val TEXT_CAPTION: Int = 0xFF686C75.toInt()
    const val TEXT_MUTED: Int = 0xFF8E929B.toInt()
    const val TEXT_WATERMARK: Int = 0x557A7D85
    const val TEXT_ON_DARK: Int = 0xFFF7F6F2.toInt()
    const val TEXT_ON_DARK_DIM: Int = 0xFFA2A7B2.toInt()

    // --- 单一主强调色：NASA 国际宇航橙 ---
    const val ACCENT_ORANGE: Int = 0xFFD65A31.toInt()
    const val ACCENT_ORANGE_HOVER: Int = 0xFFE3683E.toInt()
    const val ACCENT_ORANGE_SOFT: Int = 0x24D65A31

    // --- 《星空（Starfield）》群星组织 4 段遥测细色带 ---
    const val RIBBON_CRIMSON: Int = 0xFFC84B31.toInt()
    const val RIBBON_OCHRE: Int = 0xFFD97D3A.toInt()
    const val RIBBON_SAND_GOLD: Int = 0xFFC99A49.toInt()
    const val RIBBON_DEEP_NAVY: Int = 0xFF2E5B88.toInt()
    const val RIBBON_SWEEP_GLINT: Int = 0x55FFF8EA

    // --- 克制的功能语义色 ---
    const val TECH_NAVY: Int = 0xFF2E5B88.toInt()
    const val STATE_OK: Int = 0xFF347857.toInt()
    const val STATE_WARN: Int = 0xFFC7772E.toInt()
    const val STATE_DANGER: Int = 0xFFB83A3A.toInt()

    // --- 栅格尺寸常量 ---
    const val TOP_BAR_HEIGHT: Int = 34
    const val RIBBON_HEIGHT: Int = 2
    const val FOOTER_HEIGHT: Int = 34
    const val OUTER_PAD: Int = 12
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
        PanelMetricTone.NEUTRAL -> INK_CONSOLE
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

    fun drawOutline(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, color: Int) {
        if (w <= 1 || h <= 1) return
        g.drawManaged {
            g.fill(x, y, x + w, y + 1, color)
            g.fill(x, y + h - 1, x + w, y + h, color)
            g.fill(x, y + 1, x + 1, y + h - 1, color)
            g.fill(x + w - 1, y + 1, x + w, y + h - 1, color)
        }
    }

    /**
     * 绘制主窗口工业双层外骨骼边框与四角精密定位卡扣（Endfield 机壳金属质感，单批提交）。
     */
    fun drawIndustrialShellFrame(g: GuiGraphics, sx: Int, sy: Int, sw: Int, sh: Int) {
        g.drawManaged {
            // 外层 1px 钨钢黑框 + 内层 1px 钛灰压线
            g.fill(sx, sy, sx + sw, sy + 1, LINE_SHELL_OUTER)
            g.fill(sx, sy + sh - 1, sx + sw, sy + sh, LINE_SHELL_OUTER)
            g.fill(sx, sy + 1, sx + 1, sy + sh - 1, LINE_SHELL_OUTER)
            g.fill(sx + sw - 1, sy + 1, sx + sw, sy + sh - 1, LINE_SHELL_OUTER)

            g.fill(sx + 1, sy + 1, sx + sw - 1, sy + 2, LINE_SHELL_INNER)
            g.fill(sx + 1, sy + sh - 2, sx + sw - 1, sy + sh - 1, LINE_SHELL_INNER)
            g.fill(sx + 1, sy + 2, sx + 2, sy + sh - 2, LINE_SHELL_INNER)
            g.fill(sx + sw - 2, sy + 2, sx + sw - 1, sy + sh - 2, LINE_SHELL_INNER)

            // 四角工业加厚 L 型金属定位夹（长 9px，厚 2px）
            val brk = 9
            g.fill(sx - 1, sy - 1, sx + brk, sy + 1, INK_CONSOLE)
            g.fill(sx - 1, sy - 1, sx + 1, sy + brk, INK_CONSOLE)
            g.fill(sx + sw - brk, sy - 1, sx + sw + 1, sy + 1, INK_CONSOLE)
            g.fill(sx + sw - 1, sy - 1, sx + sw + 1, sy + brk, INK_CONSOLE)
            g.fill(sx - 1, sy + sh - 1, sx + brk, sy + sh + 1, INK_CONSOLE)
            g.fill(sx - 1, sy + sh - brk, sx + 1, sy + sh + 1, INK_CONSOLE)
            g.fill(sx + sw - brk, sy + sh - 1, sx + sw + 1, sy + sh + 1, ACCENT_ORANGE)
            g.fill(sx + sw - 1, sy + sh - brk, sx + sw + 1, sy + sh + 1, ACCENT_ORANGE)
        }
    }

    /**
     * 绘制亚像素抗锯齿斜切实心几何块（委托 [SmoothVectorRenderer] 同批写入 `RenderType.gui()` 并在单次 `drawManaged` 内提交）。
     */
    fun drawChamferedBox(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        chamferBottomRight: Int = 6,
        fillColor: Int,
        chamferTopLeft: Int = 0,
        outlineColor: Int = TRANSPARENT
    ) {
        if (w <= 1 || h <= 1) return
        g.drawManaged {
            SmoothVectorRenderer.drawSmoothChamferedBox(
                g,
                x.toFloat(),
                y.toFloat(),
                w.toFloat(),
                h.toFloat(),
                chamferTopLeft.toFloat(),
                chamferBottomRight.toFloat(),
                fillColor
            )
            if ((outlineColor ushr 24) != 0) {
                SmoothVectorRenderer.drawSmoothChamferedOutline(
                    g,
                    x.toFloat(),
                    y.toFloat(),
                    w.toFloat(),
                    h.toFloat(),
                    chamferTopLeft.toFloat(),
                    chamferBottomRight.toFloat(),
                    1.0f,
                    outlineColor
                )
            }
        }
    }

    /**
     * 绘制融合「终末地工业铝塑模组切面」与「NASA 仪器图纸」的多层质感卡片（全层合并为单次 `drawManaged` 提交）：
     * - 底部柔和接触落差阴影 + 右下 `5px` 抗锯齿 `45°` 斜切主体 + 顶侧纯白高光切面 + 双段式工业顶锚标（`━━━━━ ▪`）。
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
        anchorWidth: Int = 32,
        chamferBottomRight: Int = 5,
        hatchOffsetShadow: Boolean = false
    ) {
        if (w <= 4 || h <= 4) return
        val fx = x.toFloat()
        val fy = y.toFloat()
        val fw = w.toFloat()
        val fh = h.toFloat()
        val cbr = chamferBottomRight.toFloat()

        g.drawManaged {
            // 1. 底部落差微阴影或工业斜纹衬影
            if (hatchOffsetShadow) {
                SmoothVectorRenderer.drawSmoothDiagonalHatch(g, fx + 4f, fy + fh, fw - 4f, 4.5f, LINE_HATCH, 5.5f, 1.0f, 0f)
                SmoothVectorRenderer.drawSmoothDiagonalHatch(g, fx + fw, fy + 4f, 4.5f, fh - 4f, LINE_HATCH, 5.5f, 1.0f, 0f)
            } else {
                SmoothVectorRenderer.drawSmoothChamferedBox(g, fx + 1.2f, fy + 1.8f, fw, fh, 0f, cbr, PAPER_CARD_SHADOW)
            }

            // 2. 抗锯齿斜切面板主体与顶侧 1px 纯白金属高光倒角
            SmoothVectorRenderer.drawSmoothChamferedBox(g, fx, fy, fw, fh, 0f, cbr, bgColor)
            g.fill(x + 1, y + 1, x + w - 1, y + 2, PAPER_CARD_SPECULAR)

            // 3. 贴合斜切角的抗锯齿模具细边框
            SmoothVectorRenderer.drawSmoothChamferedOutline(g, fx, fy, fw, fh, 0f, cbr, 1.0f, borderColor)

            // 4. 终末地风格双段式顶锚重横梁：[━━━━━ ▪]
            if (anchorWidth > 0) {
                val aw = min(anchorWidth, w - 12)
                if (aw > 4) {
                    g.fill(x, y, x + aw, y + 3, anchorColor)
                    if (x + aw + 7 < x + w) {
                        g.fill(x + aw + 2, y, x + aw + 7, y + 3, ACCENT_ORANGE)
                    }
                }
            }
        }
    }

    /**
     * 绘制抗锯齿实心状态圆点（替代粗糙的 4x4 像素方块）。
     */
    fun drawStatusDot(g: GuiGraphics, centerX: Float, centerY: Float, radius: Float = 2.4f, color: Int) {
        g.drawManaged {
            SmoothVectorRenderer.drawSmoothDisc(g, centerX, centerY, radius, color)
        }
    }

    /**
     * 绘制顶栏正下方的《星空》群星组织 4 段遥测细色带（带周期性柔和微光扫掠，单批提交）。
     */
    fun drawConstellationRibbon(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int = RIBBON_HEIGHT, ageSeconds: Double = 0.0) {
        if (w <= 4 || h <= 0) return
        val s1 = w / 4
        val s2 = (w * 2) / 4
        val s3 = (w * 3) / 4
        g.drawManaged {
            g.fill(x, y, x + s1, y + h, RIBBON_CRIMSON)
            g.fill(x + s1, y, x + s2, y + h, RIBBON_OCHRE)
            g.fill(x + s2, y, x + s3, y + h, RIBBON_SAND_GOLD)
            g.fill(x + s3, y, x + w, y + h, RIBBON_DEEP_NAVY)

            val cycle = (ageSeconds % 6.0) / 6.0
            if (cycle < 0.45) {
                val norm = (cycle / 0.45).toFloat()
                val glintW = 36
                val gx = x + ((w - glintW) * norm).roundToInt()
                g.fill(gx, y, min(x + w, gx + glintW), y + h, RIBBON_SWEEP_GLINT)
            }
        }
    }

    /**
     * 在顶栏空白过渡区绘制终末地工业机能风的等距遥测脉冲细竖线阵列（单批提交）。
     */
    fun drawConsoleTelemetryTicks(g: GuiGraphics, x: Int, y: Int, availableWidth: Int, barHeight: Int, ageSeconds: Double) {
        val barCount = 10
        val step = 5
        val totalW = barCount * step
        if (availableWidth < totalW + 16) return
        val startX = x + (availableWidth - totalW) / 2
        val centerY = y + barHeight / 2
        val wavePos = ((ageSeconds * 1.8) % (barCount + 4.0)) - 2.0

        g.drawManaged {
            for (i in 0 until barCount) {
                val dist = i.toDouble() - wavePos
                val pulse = exp(-(dist * dist) * 0.75).toFloat().coerceIn(0f, 1f)
                val halfH = (2.5f + pulse * 4.0f).roundToInt()
                val col = lerpArgb(INK_CONSOLE_TICK, RIBBON_SAND_GOLD, pulse * 0.85f)
                val bx = startX + i * step
                g.fill(bx, centerY - halfH, bx + 2, centerY + halfH, col)
            }
        }
    }

    /**
     * 绘制抗锯齿编号斜切黑标（如 `No.01`、`No.02`），返回占用宽度。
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
        drawChamferedBox(g, x, y, boxW, boxH, chamferBottomRight = 3, fillColor = bgColor, chamferTopLeft = 2)
        g.drawString(font, label, x + 5, y + 3, fgColor, false)
        return boxW
    }

    /**
     * 绘制抗锯齿 `45°` 工业斜纹剖面条（支持传入 `phaseOffsetPx` 产生极缓慢的机械纹理位移）。
     */
    fun drawDiagonalHatch(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        color: Int = LINE_HATCH,
        stepPx: Float = 6.0f,
        thickness: Float = 1.0f,
        phaseOffsetPx: Float = 0f
    ) {
        g.drawManaged {
            SmoothVectorRenderer.drawSmoothDiagonalHatch(
                g,
                x.toFloat(),
                y.toFloat(),
                w.toFloat(),
                h.toFloat(),
                color,
                stepPx,
                thickness,
                phaseOffsetPx
            )
        }
    }

    /**
     * 绘制视口底层「冷钛渐变底槽 + 工业十字分度点阵 + NASA×终末地动态天体测绘仪」环境衬底（纯几何合批为单次提交）。
     */
    fun drawOrbitalBackdrop(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        ageSeconds: Double
    ) {
        g.drawManaged {
            // 1. 细腻的纵向冷暖钛铝底槽渐变填充
            g.fillGradient(x, y, x + w, y + h, TRAY_GRADIENT_TOP, TRAY_GRADIENT_BOTTOM)

            // 2. 工业工程图纸十字对位靶标点阵
            val gridStep = 48
            var gy = y + 24
            while (gy < y + h - 14) {
                var gx = x + 28
                while (gx < x + w - 14) {
                    g.fill(gx - 2, gy, gx + 3, gy + 1, LINE_TOPO_GRID)
                    g.fill(gx, gy - 2, gx + 1, gy + 3, LINE_TOPO_GRID)
                    gx += gridStep
                }
                gy += gridStep
            }

            // 3. 右侧抗锯齿动态天体测绘仪与游标刻度环
            SmoothVectorRenderer.drawIndustrialAstrolabeBackdrop(
                g,
                x.toFloat(),
                y.toFloat(),
                w.toFloat(),
                h.toFloat(),
                ageSeconds,
                LINE_ASTROLABE_MAIN,
                LINE_ASTROLABE_ACCENT
            )
        }

        // 4. 左下角克制的工业铭牌水印刻字
        if (w >= 300 && h >= 140) {
            g.drawString(
                font,
                "SYS // EPIPHY INDUSTRIAL TELEMETRY & SURFACE PLATFORM",
                x + 12,
                y + h - 18,
                TEXT_WATERMARK,
                false
            )
        }
    }

    /**
     * 绘制抗锯齿矢量实线/虚线与终点实心三角箭头。
     */
    fun drawVectorConnector(
        g: GuiGraphics,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        color: Int,
        thickness: Float = 1.35f,
        dashed: Boolean = false,
        arrowAtEnd: Boolean = false
    ) {
        g.drawManaged {
            SmoothVectorRenderer.drawSmoothConnector(g, x0, y0, x1, y1, color, thickness, dashed, arrowAtEnd)
        }
    }
}
