// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.panel.PanelMetricTone
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import kotlin.math.roundToInt

/**
 * Epiphy 控制面板集中式工业几何视觉令牌与基础构图原语。
 *
 * 设计规范与已知边界：
 * - 借鉴现代工业信息设计秩序（细网格分割、直角/切角锚点刻度、技术索引代号与清晰留白），不照抄外部作品版式，
 *   且严格禁用高饱和柠檬黄/明黄主色系；
 * - 采用深黑曜岩/冷板岩灰基底，搭配「昙冰青（Ice-Cyan）」主信号色与「暖珊瑚珀（Coral-Amber）」次级引导色；
 * - 已知边界：全包所有 8 位 ARGB 色值统一收口在本对象中定义，视图层动态透明度调整统一经 [withAlpha] 或 [lerpArgb] 计算。
 */
object PanelTheme {

    // --- 背景层级（深黑曜岩 ➔ 冷板岩灰） ---
    const val BG_SCREEN_SCRIM: Int = 0xCC070A0F.toInt()
    const val BG_SHELL: Int = 0xF20C1118.toInt()
    const val BG_HEADER: Int = 0xFA101722.toInt()
    const val BG_SIDEBAR: Int = 0xF50E151F.toInt()
    const val BG_VIEWPORT: Int = 0xEB111924.toInt()
    const val BG_CARD: Int = 0xE616202E.toInt()
    const val BG_CARD_ALT: Int = 0xD8131C28.toInt()
    const val BG_CARD_HOVER: Int = 0xF21D2B3D.toInt()
    const val BG_INPUT: Int = 0xF00B1017.toInt()
    const val BG_FOOTER: Int = 0xFA0E141E.toInt()
    const val BG_BADGE_DARK: Int = 0xE60A0F16.toInt()
    const val BG_TRACK_GROOVE: Int = 0xFF0A0F16.toInt()
    const val BG_SANDBOX_STAGE: Int = 0xF5090D14.toInt()

    // --- 几何网格与边框线 ---
    const val LINE_BORDER: Int = 0xFF243244.toInt()
    const val LINE_SUBTLE: Int = 0x66243244
    const val LINE_GRID_DOT: Int = 0x38354963
    const val CORNER_TICK: Int = 0xCC6482A3.toInt()
    const val TRANSPARENT: Int = 0x00000000

    // --- 文字排版层级 ---
    const val TEXT_PRIMARY: Int = 0xFFEAF2FA.toInt()
    const val TEXT_SECONDARY: Int = 0xFF9CB1C9.toInt()
    const val TEXT_MUTED: Int = 0xFF647B94.toInt()
    const val TEXT_ON_ACCENT: Int = 0xFF081018.toInt()

    // --- Epiphy 专属主辅信号色（昙冰青 + 暖珊瑚珀，零明黄色系） ---
    const val ACCENT_CYAN: Int = 0xFF4CE0E6.toInt()
    const val ACCENT_CYAN_BRIGHT: Int = 0xFF82F2F7.toInt()
    const val ACCENT_CYAN_DIM: Int = 0x334CE0E6
    const val ACCENT_CORAL: Int = 0xFFF08C5A.toInt()
    const val ACCENT_CORAL_DIM: Int = 0x33F08C5A

    // --- 运行与健康语义色 ---
    const val STATE_MINT: Int = 0xFF45C486.toInt()
    const val STATE_MINT_DIM: Int = 0x3045C486
    const val STATE_CRIMSON: Int = 0xFFE05263.toInt()
    const val STATE_CRIMSON_DIM: Int = 0x36E05263
    const val STATE_QUARANTINE: Int = 0xFFC96A9B.toInt()
    const val STATE_QUARANTINE_DIM: Int = 0x38C96A9B

    // --- 尺寸与布局栅格常量 ---
    const val HEADER_HEIGHT: Int = 38
    const val FOOTER_HEIGHT: Int = 34
    const val SIDEBAR_WIDTH: Int = 136
    const val CARD_GAP: Int = 6
    const val INNER_PAD: Int = 10

    fun withAlpha(argb: Int, alphaMultiplier: Float): Int {
        val baseA = (argb ushr 24) and 0xFF
        val effBase = if (baseA == 0) 0xFF else baseA
        val outA = (effBase * alphaMultiplier.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (outA shl 24) or (argb and 0xFFFFFF)
    }

    fun rgbOnly(argb: Int): Int = argb and 0xFFFFFF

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
        PanelMetricTone.NEUTRAL -> TEXT_SECONDARY
        PanelMetricTone.ACCENT_CYAN -> ACCENT_CYAN
        PanelMetricTone.HEALTHY_MINT -> STATE_MINT
        PanelMetricTone.WARNING_AMBER -> ACCENT_CORAL
        PanelMetricTone.FAULT_CRIMSON -> STATE_CRIMSON
    }

    fun toneDimBg(tone: PanelMetricTone): Int = when (tone) {
        PanelMetricTone.NEUTRAL -> BG_BADGE_DARK
        PanelMetricTone.ACCENT_CYAN -> ACCENT_CYAN_DIM
        PanelMetricTone.HEALTHY_MINT -> STATE_MINT_DIM
        PanelMetricTone.WARNING_AMBER -> ACCENT_CORAL_DIM
        PanelMetricTone.FAULT_CRIMSON -> STATE_CRIMSON_DIM
    }

    fun modeAccent(mode: BusOperatingMode): Int = when (mode) {
        BusOperatingMode.GOVERNED_CORE_BUS -> ACCENT_CYAN
        BusOperatingMode.PASSTHROUGH_CORE_LITE -> ACCENT_CORAL
        BusOperatingMode.FAULT_QUARANTINED -> STATE_CRIMSON
    }

    fun modeDimBg(mode: BusOperatingMode): Int = when (mode) {
        BusOperatingMode.GOVERNED_CORE_BUS -> ACCENT_CYAN_DIM
        BusOperatingMode.PASSTHROUGH_CORE_LITE -> ACCENT_CORAL_DIM
        BusOperatingMode.FAULT_QUARANTINED -> STATE_CRIMSON_DIM
    }

    /**
     * 绘制 1px 细边框矩形。
     */
    fun drawOutline(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, color: Int) {
        if (w <= 1 || h <= 1) return
        g.fill(x, y, x + w, y + 1, color)
        g.fill(x, y + h - 1, x + w, y + h, color)
        g.fill(x, y + 1, x + 1, y + h - 1, color)
        g.fill(x + w - 1, y + 1, x + w, y + h - 1, color)
    }

    /**
     * 绘制四角 L 型工业准星微刻度（赋予平面精密秩序感）。
     */
    fun drawCornerTicks(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, tickLen: Int = 4, color: Int = CORNER_TICK) {
        if (w < tickLen * 2 + 2 || h < tickLen * 2 + 2) return
        // 左上
        g.fill(x, y, x + tickLen, y + 1, color)
        g.fill(x, y, x + 1, y + tickLen, color)
        // 右上
        g.fill(x + w - tickLen, y, x + w, y + 1, color)
        g.fill(x + w - 1, y, x + w, y + tickLen, color)
        // 左下
        g.fill(x, y + h - 1, x + tickLen, y + h, color)
        g.fill(x, y + h - tickLen, x + 1, y + h, color)
        // 右下
        g.fill(x + w - tickLen, y + h - 1, x + w, y + h, color)
        g.fill(x + w - 1, y + h - tickLen, x + w, y + h, color)
    }

    /**
     * 绘制带左侧信号窄色带、细网格描边与角标的工业卡片容器。
     */
    fun drawIndustrialCard(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        bgColor: Int,
        accentColor: Int,
        borderColor: Int = LINE_BORDER,
        drawCorners: Boolean = true
    ) {
        if (w <= 2 || h <= 2) return
        g.fill(x, y, x + w, y + h, bgColor)
        drawOutline(g, x, y, w, h, borderColor)
        g.fill(x, y, x + 3, y + h, accentColor)
        if (drawCorners) {
            drawCornerTicks(g, x + 3, y, w - 3, h, 3, withAlpha(accentColor, 0.55f))
        }
    }

    /**
     * 绘制技术索引铭牌（如 `[CORE-01]`、`[SLOT #2]`），返回铭牌占用的总宽度。
     */
    fun drawIndexBadge(
        g: GuiGraphics,
        font: Font,
        text: String,
        x: Int,
        y: Int,
        fgColor: Int,
        bgColor: Int
    ): Int {
        val textW = font.width(text)
        val totalW = textW + 8
        val h = 12
        g.fill(x, y, x + totalW, y + h, bgColor)
        g.fill(x, y, x + 2, y + h, fgColor)
        g.drawString(font, text, x + 5, y + 2, fgColor, false)
        return totalW
    }

    /**
     * 在视口底层绘制稀疏几何十字微网格，营造干净的工业底图层次。
     */
    fun drawSparseDotGrid(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, step: Int = 24) {
        val s = step.coerceAtLeast(12)
        var gy = y + (s / 2)
        while (gy < y + h - 2) {
            var gx = x + (s / 2)
            while (gx < x + w - 2) {
                g.fill(gx, gy, gx + 1, gy + 1, LINE_GRID_DOT)
                gx += s
            }
            gy += s
        }
    }
}
