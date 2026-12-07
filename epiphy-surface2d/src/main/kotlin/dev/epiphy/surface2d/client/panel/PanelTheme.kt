// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.PanelMetricTone
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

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
    const val LINE_ASTROLABE_MAIN: Int = 0x306E7078
    const val LINE_ASTROLABE_ACCENT: Int = 0x42D65A31
    const val LINE_ASTROLABE_SKY: Int = 0x365D8AA8
    const val LINE_CONTOUR_TOPO: Int = 0x26666B73
    const val LINE_CONTOUR_INDEX: Int = 0x3A5C636E
    const val DIAL_GAUGE_TRACK: Int = 0x2E6E7078
    const val DIAL_SECTOR_BORDER: Int = 0xFF23262E.toInt()
    const val DIAL_SECTOR_HOVER_BG: Int = 0xFFF2EFE7.toInt()
    const val LINE_TOPO_GRID: Int = 0x5EBDB8AA
    const val TRANSPARENT: Int = 0x00000000

    // --- 字体油墨层级 ---
    const val TEXT_INK: Int = 0xFF15171C.toInt()
    const val TEXT_BODY: Int = 0xFF3A3E47.toInt()
    const val TEXT_CAPTION: Int = 0xFF686C75.toInt()
    const val TEXT_MUTED: Int = 0xFF8E929B.toInt()
    const val TEXT_WATERMARK: Int = 0x507A7D85
    const val TEXT_ON_DARK: Int = 0xFFF7F6F2.toInt()
    const val TEXT_ON_DARK_DIM: Int = 0xFFA2A7B2.toInt()

    // --- 主强调色（NASA 国际宇航橙）与克制雾钢浅蓝点缀 ---
    const val ACCENT_ORANGE: Int = 0xFFD65A31.toInt()
    const val ACCENT_ORANGE_HOVER: Int = 0xFFE3683E.toInt()
    const val ACCENT_SKY: Int = 0xFF5D8AA8.toInt()
    const val ACCENT_SKY_BRIGHT: Int = 0xFF7CB2D6.toInt()
    const val ACCENT_SKY_SOFT: Int = 0x285D8AA8
    const val ACCENT_SKY_GLOW: Int = 0x686F9FBE
    const val TOPO_CANVAS_FADE_SOLID: Int = 0xFFEAE7DE.toInt()
    const val TOPO_CANVAS_FADE_CLEAR: Int = 0x00EAE7DE

    // --- 《星空（Starfield）》群星组织 4 段遥测细色带 ---
    const val RIBBON_CRIMSON: Int = 0xFFC84B31.toInt()
    const val RIBBON_OCHRE: Int = 0xFFD97D3A.toInt()
    const val RIBBON_SAND_GOLD: Int = 0xFFC99A49.toInt()
    const val RIBBON_DEEP_NAVY: Int = 0xFF2E5B88.toInt()
    const val RIBBON_SWEEP_GLINT: Int = 0x48D2E8F5

    // --- 克制的功能语义色 ---
    const val TECH_NAVY: Int = 0xFF2E5B88.toInt()
    const val STATE_OK: Int = 0xFF347857.toInt()
    const val STATE_DANGER: Int = 0xFFB83A3A.toInt()

    // --- Studio 创作台、拾色器与概览控制中心扩展色板 ---
    const val BG_STUDIO_PASSTHROUGH_SCRIM: Int = 0x480E1015
    const val STUDIO_CANVAS_PASSTHROUGH_BG: Int = 0x3616181D
    const val STUDIO_CANVAS_OPAQUE_BG: Int = 0xFF1E222A.toInt()
    const val STUDIO_SAFE_ZONE_LINE: Int = 0x805D8AA8.toInt()
    const val STUDIO_ANCHOR_GUIDE_LINE: Int = 0x55DCD8CC
    const val STUDIO_GIZMO_FRAME: Int = 0xFFD65A31.toInt()
    const val STUDIO_CHECKER_LIGHT: Int = 0xFFEAE7DF.toInt()
    const val STUDIO_CHECKER_DARK: Int = 0xFFB5B0A4.toInt()
    const val PICKER_WHITE: Int = 0xFFFFFFFF.toInt()
    const val PICKER_BLACK: Int = 0xFF000000.toInt()
    const val SPARKLINE_FILL_SOFT: Int = 0x34D65A31
    const val SPARKLINE_SKY_LINE: Int = 0xFF5D8AA8.toInt()
    const val SPARKLINE_REF_60FPS: Int = 0x78347857
    const val SPARKLINE_REF_30FPS: Int = 0x78D65A31
    const val SPARKLINE_GRID: Int = 0x30686C75
    const val AUTH_MSA_BADGE: Int = 0xFF347857.toInt()
    const val AUTH_THIRD_PARTY_BADGE: Int = 0xFF2E5B88.toInt()
    const val AUTH_OFFLINE_BADGE: Int = 0xFFC99A49.toInt()
    const val DIAL_CENTER_RING_SUBTLE: Int = 0x4A6E7078
    const val PAPER_CARD_TERMINAL: Int = 0xE6FAF9F5.toInt()
    const val PAPER_CARD_TERMINAL_HOVER: Int = 0xF6FFFFFF.toInt()
    const val OVERVIEW_POD_IDLE: Int = 0xD8FAF9F5.toInt()
    const val OVERVIEW_POD_ACTIVE: Int = 0xF2FFFFFF.toInt()
    const val PARALLAX_SHADOW: Int = 0x2216181D
    const val DROPDOWN_BG: Int = 0xFFFAF9F5.toInt()
    const val SCROLLBAR_TRACK: Int = 0x44BEB9AC
    const val SCROLLBAR_THUMB: Int = 0xFF686C75.toInt()
    const val SCROLLBAR_THUMB_ACTIVE: Int = 0xFFD65A31.toInt()
    const val FULLSCREEN_BAR_BG: Int = 0xDC16181D.toInt()

    val STUDIO_COLOR_SWATCHES: IntArray = intArrayOf(
        0xFFD65A31.toInt(),
        0xFF5D8AA8.toInt(),
        0xFF347857.toInt(),
        0xFFC99A49.toInt(),
        0xFFE8E5DC.toInt(),
        0xFF16181D.toInt(),
        0xFFB83A3A.toInt(),
        0xFF4BA8D8.toInt(),
        0xFF9C72C8.toInt(),
        0xFFFFFFFF.toInt()
    )

    // --- 栅格尺寸常量 ---
    const val TOP_BAR_HEIGHT: Int = 34
    const val RIBBON_HEIGHT: Int = 2
    const val FOOTER_HEIGHT: Int = 34
    const val OUTER_PAD: Int = 12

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
        g.fill(x, y, x + w, y + 1, color)
        g.fill(x, y + h - 1, x + w, y + h, color)
        g.fill(x, y + 1, x + 1, y + h - 1, color)
        g.fill(x + w - 1, y + 1, x + w, y + h - 1, color)
    }

    /**
     * 绘制主窗口工业双层外骨骼边框与四角精密定位卡扣（Endfield 机壳金属质感，右下橙 + 左上浅蓝点缀）。
     */
    fun drawIndustrialShellFrame(g: GuiGraphics, sx: Int, sy: Int, sw: Int, sh: Int) {
        g.fill(sx, sy, sx + sw, sy + 1, LINE_SHELL_OUTER)
        g.fill(sx, sy + sh - 1, sx + sw, sy + sh, LINE_SHELL_OUTER)
        g.fill(sx, sy + 1, sx + 1, sy + sh - 1, LINE_SHELL_OUTER)
        g.fill(sx + sw - 1, sy + 1, sx + sw, sy + sh - 1, LINE_SHELL_OUTER)

        g.fill(sx + 1, sy + 1, sx + sw - 1, sy + 2, LINE_SHELL_INNER)
        g.fill(sx + 1, sy + sh - 2, sx + sw - 1, sy + sh - 1, LINE_SHELL_INNER)
        g.fill(sx + 1, sy + 2, sx + 2, sy + sh - 2, LINE_SHELL_INNER)
        g.fill(sx + sw - 2, sy + 2, sx + sw - 1, sy + sh - 2, LINE_SHELL_INNER)

        // 四角工业加厚 L 型金属定位夹（定位夹使用深碳色，右下角保留橙色强调）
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

    /**
     * 绘制亚像素抗锯齿斜切实心几何块（直接写入 `RenderType.gui()` 同批合批，无多余 flush）。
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

    /**
     * 绘制融合「终末地工业铝塑模组切面」与「NASA 仪器图纸」的多层质感卡片（同批合批，无碎片 flush）。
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
        hatchOffsetShadow: Boolean = false,
        shadowOffsetX: Float = 1.2f,
        shadowOffsetY: Float = 1.8f
    ) {
        if (w <= 4 || h <= 4) return
        val fx = x.toFloat()
        val fy = y.toFloat()
        val fw = w.toFloat()
        val fh = h.toFloat()
        val cbr = chamferBottomRight.toFloat()

        // 1. 底部落差微阴影或工业斜纹衬影（支持随深度视差动态偏移投影，增强立体悬浮层次）
        if (hatchOffsetShadow) {
            SmoothVectorRenderer.drawSmoothDiagonalHatch(g, fx + 4f + (shadowOffsetX - 1.2f) * 0.4f, fy + fh, fw - 4f, 4.5f, LINE_HATCH, 5.5f, 1.0f, 0f)
            SmoothVectorRenderer.drawSmoothDiagonalHatch(g, fx + fw, fy + 4f + (shadowOffsetY - 1.8f) * 0.4f, 4.5f, fh - 4f, LINE_HATCH, 5.5f, 1.0f, 0f)
        } else {
            SmoothVectorRenderer.drawSmoothChamferedBox(g, fx + shadowOffsetX, fy + shadowOffsetY, fw, fh, 0f, cbr, PAPER_CARD_SHADOW)
        }

        // 2. 抗锯齿斜切面板主体与顶侧 1px 纯白金属高光倒角
        SmoothVectorRenderer.drawSmoothChamferedBox(g, fx, fy, fw, fh, 0f, cbr, bgColor)
        g.fill(x + 1, y + 1, x + w - 1, y + 2, PAPER_CARD_SPECULAR)

        // 3. 贴合斜切角的抗锯齿模具细边框
        SmoothVectorRenderer.drawSmoothChamferedOutline(g, fx, fy, fw, fh, 0f, cbr, 1.0f, borderColor)

        // 4. 终末地风格双段式顶锚重横梁：[━━━━━ ▪]（副锚点使用通用强调色）
        if (anchorWidth > 0) {
            val aw = min(anchorWidth, w - 12)
            if (aw > 4) {
                g.fill(x, y, x + aw, y + 3, anchorColor)
                if (x + aw + 7 < x + w) {
                    val accentDot = if (anchorColor == ACCENT_ORANGE) INK_CONSOLE else ACCENT_ORANGE
                    g.fill(x + aw + 2, y, x + aw + 7, y + 3, accentDot)
                }
            }
        }
    }

    /**
     * 绘制抗锯齿实心状态圆点（替代粗糙的 4x4 像素方块）。
     */
    fun drawStatusDot(g: GuiGraphics, centerX: Float, centerY: Float, radius: Float = 2.4f, color: Int) {
        SmoothVectorRenderer.drawSmoothDisc(g, centerX, centerY, radius, color)
    }

    /**
     * 绘制顶栏正下方的《星空》群星组织 4 段遥测细色带（带浅蓝轨道扫掠微光）。
     */
    fun drawConstellationRibbon(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int = RIBBON_HEIGHT, ageSeconds: Double = 0.0) {
        if (w <= 4 || h <= 0) return
        val s1 = w / 4
        val s2 = (w * 2) / 4
        val s3 = (w * 3) / 4
        g.fill(x, y, x + s1, y + h, RIBBON_CRIMSON)
        g.fill(x + s1, y, x + s2, y + h, RIBBON_OCHRE)
        g.fill(x + s2, y, x + s3, y + h, RIBBON_SAND_GOLD)
        g.fill(x + s3, y, x + w, y + h, RIBBON_DEEP_NAVY)

        val cycle = (ageSeconds % 5.2) / 5.2
        if (cycle < 0.48) {
            val norm = (cycle / 0.48).toFloat()
            val glintW = 42
            val gx = x + ((w - glintW) * norm).roundToInt()
            g.fill(gx, y, min(x + w, gx + glintW), y + h, RIBBON_SWEEP_GLINT)
        }
    }

    /**
     * 在顶栏空白过渡区绘制终末地工业机能风的等距遥测脉冲细竖线阵列（宇航橙 + 浅蓝双波段）。
     */
    fun drawConsoleTelemetryTicks(g: GuiGraphics, x: Int, y: Int, availableWidth: Int, barHeight: Int, ageSeconds: Double) {
        val barCount = 12
        val step = 5
        val totalW = barCount * step
        if (availableWidth < totalW + 16) return
        val startX = x + (availableWidth - totalW) / 2
        val centerY = y + barHeight / 2
        val wavePos = ((ageSeconds * 1.9) % (barCount + 4.0)) - 2.0

        for (i in 0 until barCount) {
            val dist = i.toDouble() - wavePos
            val pulse = exp(-(dist * dist) * 0.62).toFloat().coerceIn(0f, 1f)
            val halfH = (2.2f + pulse * 4.2f).roundToInt()
            // 前半列呈清冽雾钢浅蓝波段，峰值自然衔接至宇航橙沙金，兼顾冷暖仪器质感
            val bandRatio = (i.toFloat() / (barCount - 1).coerceAtLeast(1))
            val baseTone = lerpArgb(ACCENT_SKY_BRIGHT, ACCENT_ORANGE, bandRatio * 0.65f)
            val col = lerpArgb(INK_CONSOLE_TICK, baseTone, pulse * 0.90f)
            val bx = startX + i * step
            g.fill(bx, centerY - halfH, bx + 2, centerY + halfH, col)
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

    /**
     * 绘制视口底层「冷钛渐变底槽 + 工业十字分度点阵 + NASA×终末地动态天体测绘仪（含浅蓝轨道点缀）」环境衬底。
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

        // 3. 保持非概览子页面简洁清晰的钛铝工业底槽与点阵（等高线与控制盘仅在概览主页面渲染）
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
     * 仅主页面（概览控制中心）使用的测绘等高线、控制圆盘与微弱视差衬底，其余子界面禁止加载此视觉密度。
     */
    @JvmOverloads
    fun drawOverviewControlCenterBackdrop(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        ageSeconds: Double,
        parallaxX: Float = 0f,
        parallaxY: Float = 0f
    ) {
        g.fillGradient(x, y, x + w, y + h, TRAY_GRADIENT_TOP, TRAY_GRADIENT_BOTTOM)
        val px = parallaxX.coerceIn(-1f, 1f) * 11f
        val py = parallaxY.coerceIn(-1f, 1f) * 8f

        // 远景十字测绘靶标点阵（与地形等高线呈错层慢速反向漂移）
        val gridStep = 48
        val gxShift = (-px * 0.35f).roundToInt()
        val gyShift = (-py * 0.35f).roundToInt()
        var gy = y + 24 + gyShift
        while (gy < y + h - 8) {
            if (gy >= y + 6) {
                var gx = x + 28 + gxShift
                while (gx < x + w - 8) {
                    if (gx >= x + 6) {
                        g.fill(gx - 2, gy, gx + 3, gy + 1, LINE_TOPO_GRID)
                        g.fill(gx, gy - 2, gx + 1, gy + 3, LINE_TOPO_GRID)
                    }
                    gx += gridStep
                }
            }
            gy += gridStep
        }

        if (w >= 200 && h >= 120) {
            SmoothVectorRenderer.drawTopographicContourLines(
                g,
                x.toFloat() - px * 0.85f,
                y.toFloat() - py * 0.85f,
                w.toFloat(),
                h.toFloat(),
                ageSeconds,
                LINE_CONTOUR_TOPO,
                LINE_CONTOUR_INDEX
            )
        }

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

    fun packArgb(a: Int, r: Int, g: Int, b: Int): Int {
        val ca = a.coerceIn(0, 255)
        val cr = r.coerceIn(0, 255)
        val cg = g.coerceIn(0, 255)
        val cb = b.coerceIn(0, 255)
        return (ca shl 24) or (cr shl 16) or (cg shl 8) or cb
    }

    fun hsvToArgb(hueDeg: Float, sat: Float, value: Float, alpha: Float = 1f): Int {
        val h = ((hueDeg % 360f) + 360f) % 360f
        val s = sat.coerceIn(0f, 1f)
        val v = value.coerceIn(0f, 1f)
        val c = v * s
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val m = v - c
        val (rf, gf, bf) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return packArgb(
            (alpha.coerceIn(0f, 1f) * 255f).roundToInt(),
            ((rf + m) * 255f).roundToInt(),
            ((gf + m) * 255f).roundToInt(),
            ((bf + m) * 255f).roundToInt()
        )
    }

    /**
     * 将 ARGB 整数转换为 `(hueDeg, saturation, value, alpha)` 四元组，便于单元测试与拾色器双向同步。
     */
    fun argbToHsv(argb: Int): FloatArray {
        val a = ((argb ushr 24) and 0xFF) / 255f
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val delta = maxC - minC
        val hue = when {
            delta <= 1e-5f -> 0f
            maxC == r -> 60f * (((g - b) / delta) % 6f)
            maxC == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        val sat = if (maxC <= 1e-5f) 0f else delta / maxC
        return floatArrayOf(hue, sat, maxC, a)
    }

    fun parseHexColor(raw: String?, allowAlpha: Boolean, fallbackArgb: Int = ACCENT_ORANGE): Int {
        if (raw.isNullOrBlank()) return fallbackArgb
        val clean = raw.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
        val parsed = clean.toLongOrNull(16) ?: return fallbackArgb
        return when (clean.length) {
            6 -> {
                val r = ((parsed ushr 16) and 0xFF).toInt()
                val g = ((parsed ushr 8) and 0xFF).toInt()
                val b = (parsed and 0xFF).toInt()
                packArgb(255, r, g, b)
            }
            8 -> {
                val a = if (allowAlpha) ((parsed ushr 24) and 0xFF).toInt() else 255
                val r = ((parsed ushr 16) and 0xFF).toInt()
                val g = ((parsed ushr 8) and 0xFF).toInt()
                val b = (parsed and 0xFF).toInt()
                packArgb(a, r, g, b)
            }
            else -> fallbackArgb
        }
    }

    fun formatHexColor(argb: Int, includeAlpha: Boolean): String {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return if (includeAlpha) {
            String.format(java.util.Locale.ROOT, "#%02X%02X%02X%02X", a, r, g, b)
        } else {
            String.format(java.util.Locale.ROOT, "#%02X%02X%02X", r, g, b)
        }
    }

    fun drawCheckerboardRect(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, cellSize: Int = 4) {
        if (w <= 0 || h <= 0) return
        val step = cellSize.coerceAtLeast(2)
        var ry = y
        var rowIdx = 0
        while (ry < y + h) {
            val cy1 = min(y + h, ry + step)
            var rx = x
            var colIdx = 0
            while (rx < x + w) {
                val cx1 = min(x + w, rx + step)
                val col = if (((rowIdx + colIdx) and 1) == 0) STUDIO_CHECKER_LIGHT else STUDIO_CHECKER_DARK
                g.fill(rx, ry, cx1, cy1, col)
                rx += step
                colIdx++
            }
            ry += step
            rowIdx++
        }
    }

    fun drawSparklinePlot(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        values: FloatArray,
        count: Int,
        maxScale: Float,
        lineColor: Int = ACCENT_ORANGE
    ) {
        if (w < 12 || h < 8 || count <= 1 || values.isEmpty()) return
        val n = min(count, values.size)
        val peak = maxScale.coerceAtLeast(1f)
        g.fill(x, y + h - 1, x + w, y + h, LINE_HAIRLINE)
        var prevX = x.toFloat()
        var prevY = y + h - 1f - ((values[0].coerceIn(0f, peak) / peak) * (h - 3f))
        for (i in 1 until n) {
            val t = i.toFloat() / (n - 1).toFloat()
            val curX = x + t * (w - 1f)
            val curY = y + h - 1f - ((values[i].coerceIn(0f, peak) / peak) * (h - 3f))
            val rx0 = prevX.roundToInt()
            val rx1 = curX.roundToInt().coerceAtLeast(rx0 + 1)
            val ryTop = ((prevY + curY) * 0.5f).roundToInt().coerceIn(y, y + h - 1)
            g.fill(rx0, ryTop, rx1, y + h - 1, SPARKLINE_FILL_SOFT)
            SmoothVectorRenderer.drawSmoothConnector(g, prevX, prevY, curX, curY, lineColor, 1.25f, false, false)
            prevX = curX
            prevY = curY
        }
    }

    /**
     * 按真实时间窗口渲染帧耗时性能曲线，含清晰 Y 轴毫秒刻度、防重叠 60/30 FPS 参考线、时间刻度与悬停毫秒探针。
     */
    @JvmOverloads
    fun drawTimeSeriesPerformancePlot(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        timesMs: FloatArray,
        normXs: FloatArray,
        count: Int,
        maxScale: Float,
        windowSec: Int,
        mouseX: Int,
        mouseY: Int,
        p95Ms: Float = 0f
    ) {
        if (w < 68 || h < 34) return
        val yAxisW = 28
        val gx = x + yAxisW
        val gw = (w - yAxisW).coerceAtLeast(24)
        val plotTop = y + 3
        val plotBottom = y + h - 11
        val plotH = (plotBottom - plotTop).coerceAtLeast(12)

        // 按 P95 自适应收敛量程上限，避免单次大尖峰压平全曲线
        val refScale = if (p95Ms > 1f) (p95Ms * 1.45f) else maxScale
        val peak = when {
            refScale <= 36f -> 36f
            refScale <= 50f -> 50f
            refScale <= 80f -> 80f
            refScale <= 120f -> 120f
            else -> 160f
        }

        // 左侧 Y 轴毫秒刻度与网格线
        val yMid = plotTop + (plotH * 0.5f).roundToInt()
        g.fill(gx, plotTop, gx + gw, plotTop + 1, SPARKLINE_GRID)
        g.fill(gx, yMid, gx + gw, yMid + 1, SPARKLINE_GRID)
        g.fill(gx, plotBottom, gx + gw, plotBottom + 1, LINE_HAIRLINE)
        g.fill(gx, plotTop, gx + 1, plotBottom + 1, LINE_HAIRLINE)

        val topLbl = "${peak.roundToInt()}ms"
        val midLbl = "${(peak * 0.5f).roundToInt()}"
        val botLbl = "0"
        g.drawString(font, topLbl, gx - font.width(topLbl) - 3, plotTop, TEXT_CAPTION, false)
        g.drawString(font, midLbl, gx - font.width(midLbl) - 3, yMid - 4, TEXT_CAPTION, false)
        g.drawString(font, botLbl, gx - font.width(botLbl) - 3, plotBottom - 7, TEXT_CAPTION, false)

        // 60F (16.7ms) / 30F (33.3ms) 参考线与自动错开防重叠标签
        val has60 = peak >= 17f
        val has30 = peak >= 34f
        val y60 = if (has60) (plotBottom - (16.67f / peak) * (plotH - 2f)).roundToInt().coerceIn(plotTop + 2, plotBottom - 2) else -100
        val y30 = if (has30) (plotBottom - (33.33f / peak) * (plotH - 2f)).roundToInt().coerceIn(plotTop + 2, plotBottom - 2) else -100
        val collide = has60 && has30 && kotlin.math.abs(y60 - y30) < 10

        if (has60) {
            g.fill(gx + 1, y60, gx + gw, y60 + 1, SPARKLINE_REF_60FPS)
            val l60X = if (collide) (gx + 3) else (gx + gw - font.width("60F") - 2)
            g.drawString(font, "60F", l60X, (y60 - 8).coerceAtLeast(plotTop), STATE_OK, false)
        }
        if (has30) {
            g.fill(gx + 1, y30, gx + gw, y30 + 1, SPARKLINE_REF_30FPS)
            g.drawString(font, "30F", gx + gw - font.width("30F") - 2, (y30 - 8).coerceAtLeast(plotTop), ACCENT_ORANGE, false)
        }

        val n = min(count, min(timesMs.size, normXs.size))
        if (n >= 2) {
            var prevX = gx + normXs[0].coerceIn(0f, 1f) * (gw - 1f)
            var prevY = plotBottom - (timesMs[0].coerceIn(0f, peak) / peak) * (plotH - 2f)
            for (i in 1 until n) {
                val curX = gx + normXs[i].coerceIn(0f, 1f) * (gw - 1f)
                val curY = plotBottom - (timesMs[i].coerceIn(0f, peak) / peak) * (plotH - 2f)
                val dxNorm = normXs[i] - normXs[i - 1]
                if (dxNorm <= 0.12f) {
                    val rx0 = prevX.roundToInt().coerceIn(gx + 1, gx + gw - 1)
                    val rx1 = curX.roundToInt().coerceIn(rx0 + 1, gx + gw)
                    val ryMid = ((prevY + curY) * 0.5f).roundToInt().coerceIn(plotTop, plotBottom)
                    g.fill(rx0, ryMid, rx1, plotBottom, SPARKLINE_FILL_SOFT)
                    SmoothVectorRenderer.drawSmoothConnector(g, prevX, prevY, curX, curY, ACCENT_ORANGE, 1.35f, false, false)
                }
                if (timesMs[i] > peak) {
                    val clipX = curX.roundToInt().coerceIn(gx + 1, gx + gw - 2)
                    g.fill(clipX - 1, plotTop, clipX + 1, plotTop + 3, STATE_DANGER)
                }
                prevX = curX
                prevY = curY
            }
        } else if (n == 1) {
            val px = gx + normXs[0].coerceIn(0f, 1f) * (gw - 1f)
            val py = plotBottom - (timesMs[0].coerceIn(0f, peak) / peak) * (plotH - 2f)
            SmoothVectorRenderer.drawSmoothDisc(g, px, py, 2.0f, ACCENT_ORANGE)
        }

        // X 轴真实时间刻度
        val leftTick = "-${windowSec}s"
        val midTick = "-${(windowSec / 2)}s"
        val rightTick = "NOW"
        g.drawString(font, leftTick, gx, plotBottom + 2, TEXT_CAPTION, false)
        g.drawString(font, midTick, gx + gw / 2 - font.width(midTick) / 2, plotBottom + 2, TEXT_CAPTION, false)
        g.drawString(font, rightTick, gx + gw - font.width(rightTick), plotBottom + 2, TEXT_CAPTION, false)

        // 悬停准星与即时帧耗时探针
        if (n >= 1 && mouseX in gx..(gx + gw) && mouseY in y..(y + h)) {
            var bestIdx = 0
            var bestDist = Float.MAX_VALUE
            for (i in 0 until n) {
                val px = gx + normXs[i].coerceIn(0f, 1f) * (gw - 1f)
                val dist = kotlin.math.abs(px - mouseX.toFloat())
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            val hitX = gx + normXs[bestIdx].coerceIn(0f, 1f) * (gw - 1f)
            val hitY = plotBottom - (timesMs[bestIdx].coerceIn(0f, peak) / peak) * (plotH - 2f)
            val hitXi = hitX.roundToInt().coerceIn(gx + 1, gx + gw - 1)
            g.fill(hitXi, plotTop, hitXi + 1, plotBottom, SPARKLINE_SKY_LINE)
            SmoothVectorRenderer.drawSmoothDisc(g, hitX, hitY, 2.3f, ACCENT_ORANGE)
            val ms = timesMs[bestIdx].coerceAtLeast(0.1f)
            val instFps = (1000f / ms).roundToInt()
            val probeText = String.format(java.util.Locale.ROOT, "%.1fms / %dFPS", ms, instFps)
            val pillW = font.width(probeText) + 8
            val pillX = (hitXi + 5).let { if (it + pillW > gx + gw) (hitXi - pillW - 5).coerceAtLeast(gx + 1) else it }
            val pillY = plotTop + 1
            g.fill(pillX, pillY, pillX + pillW, pillY + 11, INK_CONSOLE)
            g.drawString(font, probeText, pillX + 4, pillY + 2, TEXT_ON_DARK, false)
        }
    }
}
