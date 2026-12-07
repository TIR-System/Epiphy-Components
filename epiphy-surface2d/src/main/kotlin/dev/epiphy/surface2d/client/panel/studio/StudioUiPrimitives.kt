// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import dev.epiphy.surface2d.client.panel.PanelTheme
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import kotlin.math.max

/**
 * Studio 创作台与其子模态窗共享的轻量工业斜角按钮与文本省略绘制原语（消除重复绘制逻辑）。
 *
 * 已知边界：
 * - 仅封装无状态的纯绘制与悬停判定，点击热区由各宿主界面自行登记。
 */
internal object StudioUiPrimitives {

    fun drawStudioButton(
        g: GuiGraphics,
        font: Font,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        primary: Boolean,
        active: Boolean,
        enabled: Boolean,
        mouseX: Int,
        mouseY: Int
    ) {
        val hv = enabled && mouseX in x until (x + w) && mouseY in y until (y + h)
        val bg = when {
            !enabled -> PanelTheme.PAPER_MUTED_BLOCK
            active -> PanelTheme.ACCENT_ORANGE
            primary && hv -> PanelTheme.ACCENT_ORANGE
            primary -> PanelTheme.INK_CONSOLE
            hv -> PanelTheme.PAPER_CARD_HOVER
            else -> PanelTheme.PAPER_SUBPANEL
        }
        val fg = when {
            !enabled -> PanelTheme.TEXT_MUTED
            active || primary -> PanelTheme.TEXT_ON_DARK
            else -> PanelTheme.TEXT_INK
        }
        PanelTheme.drawChamferedBox(
            g,
            x,
            y,
            w,
            h,
            chamferBottomRight = 4,
            fillColor = bg,
            outlineColor = PanelTheme.INK_CONSOLE
        )
        val clipped = ellipsize(font, label, w - 8)
        g.drawString(
            font,
            clipped,
            x + max(4, (w - font.width(clipped)) / 2),
            y + (h - 8) / 2,
            fg,
            false
        )
    }

    fun ellipsize(font: Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 8) return ""
        if (font.width(text) <= maxWidth) return text
        val ellipsis = "..."
        val ellW = font.width(ellipsis)
        val sub = font.plainSubstrByWidth(text, max(1, maxWidth - ellW))
        return sub + ellipsis
    }
}
