// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.surface2d.client.panel.PanelIndustrialWidgets
import dev.epiphy.surface2d.client.panel.PanelMotionController
import dev.epiphy.surface2d.client.panel.PanelTheme
import dev.epiphy.surface2d.client.panel.SmoothVectorRenderer
import dev.epiphy.surface2d.client.panel.tr
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import org.lwjgl.glfw.GLFW
import kotlin.math.roundToInt

/**
 * 可复用 HSVA 可视化拾色器弹窗（支持 2D 饱和度-明度光谱板、色相环/光谱条、亮度调节条、棋盘格透底 Alpha 条、十六进制输入与常用色板）。
 *
 * 架构与已知边界：
 * - 全部 ARGB 颜色运算与色板常量均由 [PanelTheme] 统一提供（零局部硬编码 8 位 ARGB 字面量）；
 * - 纯客户端 GUI 控件，无阻塞或文件 I/O，可直接供 Track C（Stage G6 GUI 接管画布）复用。
 */
class ColorPickerWidget(
    initialArgb: Int,
    private val allowAlpha: Boolean,
    private val onConfirm: (hexColor: String, argb: Int) -> Unit,
    private val onCancel: () -> Unit
) {

    private val motion = PanelMotionController()
    private val wipeScratch = FloatArray(2)

    private var hueDeg: Float
    private var saturation: Float
    private var brightness: Float
    private var alpha: Float

    private var hexText: String
    private var hexFocused: Boolean = false
    private var hexSelectionAll: Boolean = false

    private enum class DragZone { NONE, SV_BOARD, HUE_BAR, VALUE_BAR, ALPHA_BAR }
    private var dragZone: DragZone = DragZone.NONE

    private var modalX = 0
    private var modalY = 0
    private var modalW = 280
    private var modalH = 228

    private var svX = 0
    private var svY = 0
    private var svW = 148
    private var svH = 128

    private var hueX = 0
    private var hueY = 0
    private var barH = 12

    private var valX = 0
    private var valY = 0

    private var alphaX = 0
    private var alphaY = 0

    private var hexBoxX = 0
    private var hexBoxY = 0
    private var hexBoxW = 92
    private var hexBoxH = 16

    init {
        val hsv = PanelTheme.argbToHsv(initialArgb)
        hueDeg = hsv[0]
        saturation = hsv[1]
        brightness = hsv[2]
        alpha = if (allowAlpha) hsv[3] else 1f
        hexText = PanelTheme.formatHexColor(currentArgb(), allowAlpha)
    }

    fun currentArgb(): Int = PanelTheme.hsvToArgb(hueDeg, saturation, brightness, if (allowAlpha) alpha else 1f)

    fun render(g: GuiGraphics, font: Font, screenW: Int, screenH: Int, mouseX: Int, mouseY: Int) {
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = 0.0,
            targetTabW = 0.0,
            targetScrollY = 0.0,
            toastVisible = false
        )
        modalW = 288
        modalH = if (allowAlpha) 238 else 220
        modalX = (screenW - modalW) / 2
        modalY = (screenH - modalH) / 2

        g.fill(0, 0, screenW, screenH, PanelTheme.BG_SCREEN_SCRIM)
        PanelTheme.drawEditorialSheet(g, modalX, modalY, modalW, modalH, anchorColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(font, tr("epiphy_surface2d.studio.picker.colorTitle"), modalX + 10, modalY + 8, PanelTheme.TEXT_INK, false)
        drawButton(g, font, modalX + modalW - 26, modalY + 5, 16, 16, "×", false, mouseX, mouseY)

        svX = modalX + 12
        svY = modalY + 24
        svW = 152
        svH = 126
        drawSvSpectrumBoard(g, svX, svY, svW, svH)

        // 右侧色相条、明度条与预览卡
        val rightColX = svX + svW + 10
        val rightColW = modalX + modalW - 12 - rightColX

        hueX = rightColX
        hueY = svY
        drawHueBar(g, hueX, hueY, rightColW, barH)

        valX = rightColX
        valY = hueY + barH + 10
        g.drawString(font, tr("epiphy_surface2d.studio.picker.brightness"), valX, valY - 9, PanelTheme.TEXT_CAPTION, false)
        drawBrightnessBar(g, valX, valY + 2, rightColW, barH)

        var nextY = valY + barH + 14
        if (allowAlpha) {
            g.drawString(font, tr("epiphy_surface2d.studio.picker.alpha"), rightColX, nextY - 9, PanelTheme.TEXT_CAPTION, false)
            alphaX = rightColX
            alphaY = nextY + 2
            drawAlphaBar(g, alphaX, alphaY, rightColW, barH)
            nextY += barH + 14
        } else {
            alphaY = -1000
        }

        // 实时色块预览 + 棋盘格透底
        val prevW = rightColW
        val prevH = 28
        PanelTheme.drawCheckerboardRect(g, rightColX, nextY, prevW, prevH, cellSize = 5)
        g.fill(rightColX, nextY, rightColX + prevW, nextY + prevH, currentArgb())
        PanelTheme.drawOutline(g, rightColX, nextY, prevW, prevH, PanelTheme.INK_CONSOLE)

        // Hex 输入框 + Swatches
        hexBoxX = svX
        hexBoxY = svY + svH + 10
        hexBoxW = 94
        hexBoxH = 16
        g.fill(hexBoxX, hexBoxY, hexBoxX + hexBoxW, hexBoxY + hexBoxH, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(
            g,
            hexBoxX,
            hexBoxY,
            hexBoxW,
            hexBoxH,
            if (hexFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
        )
        val dispHex = if (hexFocused) "$hexText|" else hexText
        g.drawString(font, dispHex, hexBoxX + 5, hexBoxY + 4, PanelTheme.TEXT_INK, false)

        // 10 色预设色板
        val swStartX = hexBoxX + hexBoxW + 8
        for ((idx, swCol) in PanelTheme.STUDIO_COLOR_SWATCHES.withIndex()) {
            val sx = swStartX + (idx % 5) * 16
            val sy = hexBoxY + (idx / 5) * 14
            g.fill(sx, sy, sx + 13, sy + 11, swCol)
            PanelTheme.drawOutline(g, sx, sy, 13, 11, PanelTheme.INK_CONSOLE)
        }

        // 确认 / 取消按钮
        val btnW = 68
        val btnH = 18
        val btnY = modalY + modalH - btnH - 10
        val confirmX = modalX + modalW - btnW - 12
        val cancelX = confirmX - btnW - 8

        drawButton(g, font, cancelX, btnY, btnW, btnH, tr("epiphy_surface2d.panel.footer.cancelBtn"), false, mouseX, mouseY)
        drawButton(g, font, confirmX, btnY, btnW, btnH, tr("epiphy_surface2d.studio.picker.confirmBtn"), true, mouseX, mouseY)
    }

    private fun drawSvSpectrumBoard(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int) {
        val pureHue = PanelTheme.hsvToArgb(hueDeg, 1f, 1f, 1f)
        val fx0 = x.toFloat()
        val fy0 = y.toFloat()
        val fx1 = (x + w).toFloat()
        val fy1 = (y + h).toFloat()
        // GPU 双线性插值渐变叠加（白 -> 纯色相 + 透明 -> 纯黑），完全消除像素色块感
        SmoothVectorRenderer.drawGradientQuad(g, fx0, fy0, fx1, fy1, PanelTheme.PICKER_WHITE, pureHue, pureHue, PanelTheme.PICKER_WHITE)
        SmoothVectorRenderer.drawGradientQuad(g, fx0, fy0, fx1, fy1, PanelTheme.TRANSPARENT, PanelTheme.TRANSPARENT, PanelTheme.PICKER_BLACK, PanelTheme.PICKER_BLACK)
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.INK_CONSOLE)

        val curX = (x + saturation * w).roundToInt().coerceIn(x, x + w)
        val curY = (y + (1f - brightness) * h).roundToInt().coerceIn(y, y + h)
        SmoothVectorRenderer.drawSmoothDisc(g, curX.toFloat(), curY.toFloat(), 4f, PanelTheme.INK_CONSOLE)
        SmoothVectorRenderer.drawSmoothDisc(g, curX.toFloat(), curY.toFloat(), 2.5f, PanelTheme.PICKER_WHITE)
    }

    private fun drawHueBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int) {
        val segs = 6
        val fy0 = y.toFloat()
        val fy1 = (y + h).toFloat()
        for (i in 0 until segs) {
            val fx0 = x + (w * (i.toFloat() / segs))
            val fx1 = x + (w * ((i + 1).toFloat() / segs))
            val colL = PanelTheme.hsvToArgb((i * 60f) % 360f, 1f, 1f, 1f)
            val colR = PanelTheme.hsvToArgb(((i + 1) * 60f) % 360f, 1f, 1f, 1f)
            SmoothVectorRenderer.drawGradientQuad(g, fx0, fy0, fx1, fy1, colL, colR, colR, colL)
        }
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.INK_CONSOLE)
        val kx = (x + (hueDeg / 360f) * w).roundToInt().coerceIn(x + 1, x + w - 2)
        g.fill(kx - 1, y - 2, kx + 2, y + h + 2, PanelTheme.PICKER_WHITE)
        PanelTheme.drawOutline(g, kx - 1, y - 2, 3, h + 4, PanelTheme.INK_CONSOLE)
    }

    private fun drawBrightnessBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int) {
        val fullCol = PanelTheme.hsvToArgb(hueDeg, saturation, 1f, 1f)
        SmoothVectorRenderer.drawGradientQuad(
            g,
            x.toFloat(),
            y.toFloat(),
            (x + w).toFloat(),
            (y + h).toFloat(),
            PanelTheme.PICKER_BLACK,
            fullCol,
            fullCol,
            PanelTheme.PICKER_BLACK
        )
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.INK_CONSOLE)
        val kx = (x + brightness * w).roundToInt().coerceIn(x + 1, x + w - 2)
        g.fill(kx - 1, y - 2, kx + 2, y + h + 2, PanelTheme.ACCENT_ORANGE)
    }

    private fun drawAlphaBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int) {
        PanelTheme.drawCheckerboardRect(g, x, y, w, h, cellSize = 4)
        val colZero = PanelTheme.hsvToArgb(hueDeg, saturation, brightness, 0f)
        val colFull = PanelTheme.hsvToArgb(hueDeg, saturation, brightness, 1f)
        SmoothVectorRenderer.drawGradientQuad(
            g,
            x.toFloat(),
            y.toFloat(),
            (x + w).toFloat(),
            (y + h).toFloat(),
            colZero,
            colFull,
            colFull,
            colZero
        )
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.INK_CONSOLE)
        val kx = (x + alpha * w).roundToInt().coerceIn(x + 1, x + w - 2)
        g.fill(kx - 1, y - 2, kx + 2, y + h + 2, PanelTheme.INK_CONSOLE)
    }

    private fun drawButton(g: GuiGraphics, font: Font, x: Int, y: Int, w: Int, h: Int, label: String, primary: Boolean, mx: Int, my: Int) {
        val hov = mx in x until (x + w) && my in y until (y + h)
        PanelIndustrialWidgets.drawChamferButton(
            g = g,
            font = font,
            motion = motion,
            wipeSpanScratch = wipeScratch,
            id = "col.$x.$y.$w",
            label = label,
            x = x,
            y = y,
            w = w,
            h = h,
            hovered = hov,
            primary = primary
        )
    }

    fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return true
        val mx = mouseX.toInt()
        val my = mouseY.toInt()
        if (mx < modalX - 6 || mx > modalX + modalW + 6 || my < modalY - 6 || my > modalY + modalH + 6) {
            onCancel()
            return true
        }
        if (mx in (modalX + modalW - 26) until (modalX + modalW - 10) && my in (modalY + 5) until (modalY + 21)) {
            onCancel()
            return true
        }
        hexFocused = false
        hexSelectionAll = false

        val rightColX = svX + svW + 10
        val rightColW = modalX + modalW - 12 - rightColX

        if (mx in svX..(svX + svW) && my in svY..(svY + svH)) {
            dragZone = DragZone.SV_BOARD
            updateSvFromMouse(mouseX, mouseY)
            return true
        }
        if (mx in rightColX..(rightColX + rightColW) && my in (hueY - 3)..(hueY + barH + 3)) {
            dragZone = DragZone.HUE_BAR
            updateHueFromMouse(mouseX, rightColX, rightColW)
            return true
        }
        if (mx in rightColX..(rightColX + rightColW) && my in (valY + 1)..(valY + barH + 3)) {
            dragZone = DragZone.VALUE_BAR
            updateValFromMouse(mouseX, rightColX, rightColW)
            return true
        }
        if (allowAlpha && mx in rightColX..(rightColX + rightColW) && my in (alphaY - 1)..(alphaY + barH + 3)) {
            dragZone = DragZone.ALPHA_BAR
            updateAlphaFromMouse(mouseX, rightColX, rightColW)
            return true
        }
        if (mx in hexBoxX..(hexBoxX + hexBoxW) && my in hexBoxY..(hexBoxY + hexBoxH)) {
            hexFocused = true
            return true
        }
        val swStartX = hexBoxX + hexBoxW + 8
        for ((idx, swCol) in PanelTheme.STUDIO_COLOR_SWATCHES.withIndex()) {
            val sx = swStartX + (idx % 5) * 16
            val sy = hexBoxY + (idx / 5) * 14
            if (mx in sx until (sx + 13) && my in sy until (sy + 11)) {
                applyArgb(swCol)
                return true
            }
        }
        val btnW = 68
        val btnH = 18
        val btnY = modalY + modalH - btnH - 10
        val confirmX = modalX + modalW - btnW - 12
        val cancelX = confirmX - btnW - 8
        if (mx in cancelX until (cancelX + btnW) && my in btnY until (btnY + btnH)) {
            onCancel()
            return true
        }
        if (mx in confirmX until (confirmX + btnW) && my in btnY until (btnY + btnH)) {
            val col = currentArgb()
            onConfirm(PanelTheme.formatHexColor(col, allowAlpha), col)
            return true
        }
        return true
    }

    fun mouseDragged(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button != 0) return true
        val rightColX = svX + svW + 10
        val rightColW = modalX + modalW - 12 - rightColX
        when (dragZone) {
            DragZone.SV_BOARD -> updateSvFromMouse(mouseX, mouseY)
            DragZone.HUE_BAR -> updateHueFromMouse(mouseX, rightColX, rightColW)
            DragZone.VALUE_BAR -> updateValFromMouse(mouseX, rightColX, rightColW)
            DragZone.ALPHA_BAR -> updateAlphaFromMouse(mouseX, rightColX, rightColW)
            DragZone.NONE -> {}
        }
        return true
    }

    fun mouseReleased() {
        dragZone = DragZone.NONE
    }

    fun charTyped(codePoint: Char): Boolean {
        if (!hexFocused) return false
        if (SharedConstants.isAllowedChatCharacter(codePoint)) {
            val next = (if (hexSelectionAll) "" else hexText) + codePoint
            hexSelectionAll = false
            hexText = next.take(9)
            syncFromHexInput()
        }
        return true
    }

    fun keyPressed(keyCode: Int): Boolean {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            if (hexFocused) {
                hexFocused = false
            } else {
                onCancel()
            }
            return true
        }
        if (hexFocused) {
            when {
                keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                    hexText = if (hexSelectionAll) "" else hexText.dropLast(1)
                    hexSelectionAll = false
                    syncFromHexInput()
                }
                keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                    syncFromHexInput()
                    hexFocused = false
                }
                Screen.isSelectAll(keyCode) -> hexSelectionAll = true
                Screen.isPaste(keyCode) -> {
                    val pasted = Minecraft.getInstance().keyboardHandler.clipboard
                        .trim()
                        .filter { it == '#' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                    if (pasted.isNotEmpty()) {
                        hexText = pasted.take(9)
                        hexSelectionAll = false
                        syncFromHexInput()
                    }
                }
            }
            return true
        }
        return true
    }

    private fun updateSvFromMouse(mouseX: Double, mouseY: Double) {
        saturation = ((mouseX - svX) / svW.toDouble()).toFloat().coerceIn(0f, 1f)
        brightness = (1.0 - ((mouseY - svY) / svH.toDouble())).toFloat().coerceIn(0f, 1f)
        hexText = PanelTheme.formatHexColor(currentArgb(), allowAlpha)
    }

    private fun updateHueFromMouse(barX: Int, barW: Int) {
        hueDeg = (((mouseXSafe(barX, barW))) * 360f).coerceIn(0f, 359.9f)
        hexText = PanelTheme.formatHexColor(currentArgb(), allowAlpha)
    }

    private var lastDraggedMouseX: Double = 0.0
    private fun mouseXSafe(barX: Int, barW: Int): Float =
        ((lastDraggedMouseX - barX) / barW.coerceAtLeast(1).toDouble()).toFloat().coerceIn(0f, 1f)

    private fun updateHueFromMouse(mx: Double, barX: Int, barW: Int) {
        lastDraggedMouseX = mx
        updateHueFromMouse(barX, barW)
    }

    private fun updateValFromMouse(mx: Double, barX: Int, barW: Int) {
        brightness = ((mx - barX) / barW.coerceAtLeast(1).toDouble()).toFloat().coerceIn(0f, 1f)
        hexText = PanelTheme.formatHexColor(currentArgb(), allowAlpha)
    }

    private fun updateAlphaFromMouse(mx: Double, barX: Int, barW: Int) {
        alpha = ((mx - barX) / barW.coerceAtLeast(1).toDouble()).toFloat().coerceIn(0f, 1f)
        hexText = PanelTheme.formatHexColor(currentArgb(), allowAlpha)
    }

    private fun syncFromHexInput() {
        val parsed = PanelTheme.parseHexColor(hexText, allowAlpha, currentArgb())
        val hsv = PanelTheme.argbToHsv(parsed)
        hueDeg = hsv[0]
        saturation = hsv[1]
        brightness = hsv[2]
        if (allowAlpha) {
            alpha = hsv[3]
        }
    }

    private fun applyArgb(argb: Int) {
        val hsv = PanelTheme.argbToHsv(argb)
        hueDeg = hsv[0]
        saturation = hsv[1]
        brightness = hsv[2]
        if (allowAlpha) {
            alpha = hsv[3]
        }
        hexText = PanelTheme.formatHexColor(currentArgb(), allowAlpha)
    }
}
