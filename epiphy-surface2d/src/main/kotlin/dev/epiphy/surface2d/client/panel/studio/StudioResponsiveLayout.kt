// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel.studio

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Studio 创作台响应式布局与顶栏溢出菜单计算器（纯无头几何计算，硬下限 `MIN_SHELL_WIDTH = 304`，支持 304 / 320 / 454 / 宽屏多语言可达性验证）。
 */
object StudioResponsiveLayout {

    const val MIN_SHELL_WIDTH: Int = 304
    const val COMPACT_BREAKPOINT_WIDTH: Int = 500

    enum class CompactWorkspaceTab {
        PARAMS,
        PREVIEW
    }

    data class Rect(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int
    ) {
        val right: Int get() = x + w
        val bottom: Int get() = y + h
    }

    data class TopActionSpec(
        val id: String,
        val label: String,
        val active: Boolean,
        val width: Int
    )

    data class PlacedTopAction(
        val spec: TopActionSpec,
        val rect: Rect
    )

    data class TopBarLayout(
        val backRect: Rect,
        val titleX: Int,
        val visibleActions: List<PlacedTopAction>,
        val overflowActions: List<TopActionSpec>,
        val overflowButtonRect: Rect?
    )

    data class WorkspaceBodyLayout(
        val shellRect: Rect,
        val compactMode: Boolean,
        val compactHeaderRect: Rect?,
        val compactTargetSelectorRect: Rect?,
        val compactParamsTabRect: Rect?,
        val compactPreviewTabRect: Rect?,
        val targetListRect: Rect?,
        val inspectorRect: Rect?,
        val previewRect: Rect?,
        val exportBarRect: Rect
    )

    fun computeWorkspaceBodyLayout(
        viewportWidth: Int,
        viewportHeight: Int,
        shellYOffset: Int = 0,
        exportExpanded: Boolean = false,
        compactTab: CompactWorkspaceTab = CompactWorkspaceTab.PARAMS,
        topBarHeight: Int = 30,
        ribbonHeight: Int = 3
    ): WorkspaceBodyLayout {
        val marginX = if (viewportWidth < 336) max(2, (viewportWidth - 320) / 2) else 8
        val sw = max(MIN_SHELL_WIDTH, viewportWidth - marginX * 2).coerceAtMost(max(MIN_SHELL_WIDTH, viewportWidth))
        val sx = max(0, (viewportWidth - sw) / 2)
        val sh = max(210, viewportHeight - 16)
        val sy = 8 + shellYOffset
        val shell = Rect(sx, sy, sw, sh)

        val bottomBarH = if (exportExpanded) min(max(92, sh - 160), 178) else 72
        val bodyTop = sy + 2 + topBarHeight + ribbonHeight + 6
        val bodyH = max(84, (sy + sh - 6 - bottomBarH) - bodyTop)
        val exportRect = Rect(sx + 8, bodyTop + bodyH + 6, sw - 16, bottomBarH - 6)

        val compact = sw < COMPACT_BREAKPOINT_WIDTH
        if (!compact) {
            val leftW = (sw * 0.21f).roundToInt().coerceIn(116, 210)
            val rightW = (sw * 0.36f).roundToInt().coerceIn(166, 320)
            val centerW = max(140, sw - leftW - rightW - 32)
            val leftX = sx + 8
            val centerX = leftX + leftW + 8
            val rightX = centerX + centerW + 8
            return WorkspaceBodyLayout(
                shellRect = shell,
                compactMode = false,
                compactHeaderRect = null,
                compactTargetSelectorRect = null,
                compactParamsTabRect = null,
                compactPreviewTabRect = null,
                targetListRect = Rect(leftX, bodyTop, leftW, bodyH),
                inspectorRect = Rect(centerX, bodyTop, centerW, bodyH),
                previewRect = Rect(rightX, bodyTop, rightW, bodyH),
                exportBarRect = exportRect
            )
        }

        val headerH = 20
        val innerX = sx + 8
        val innerW = sw - 16
        val tabW = min(62, max(46, innerW / 5))
        val previewTabX = innerX + innerW - tabW
        val paramsTabX = previewTabX - tabW - 3
        val selectorW = max(96, paramsTabX - innerX - 6)
        val paneRect = Rect(innerX, bodyTop + headerH + 4, innerW, max(60, bodyH - headerH - 4))
        return WorkspaceBodyLayout(
            shellRect = shell,
            compactMode = true,
            compactHeaderRect = Rect(innerX, bodyTop, innerW, headerH),
            compactTargetSelectorRect = Rect(innerX, bodyTop, selectorW, headerH),
            compactParamsTabRect = Rect(paramsTabX, bodyTop, tabW, headerH),
            compactPreviewTabRect = Rect(previewTabX, bodyTop, tabW, headerH),
            targetListRect = null,
            inspectorRect = if (compactTab == CompactWorkspaceTab.PARAMS) paneRect else null,
            previewRect = if (compactTab == CompactWorkspaceTab.PREVIEW) paneRect else null,
            exportBarRect = exportRect
        )
    }

    fun computeTopBarLayout(
        barX: Int,
        barY: Int,
        barW: Int,
        backButtonWidth: Int,
        titleBlockWidth: Int,
        actions: List<TopActionSpec>,
        overflowButtonWidth: Int = 26
    ): TopBarLayout {
        val backRect = Rect(barX + 6, barY + 6, backButtonWidth, 18)
        val titleX = backRect.right + 6
        val minActionLeft = titleX + min(titleBlockWidth, max(54, barW / 4)) + 8
        val rightEdge = barX + barW - 6
        val gap = 4

        val totalNeeded = actions.sumOf { it.width } + max(0, actions.size - 1) * gap
        if (rightEdge - totalNeeded >= minActionLeft) {
            var cursorR = rightEdge
            val placed = ArrayList<PlacedTopAction>(actions.size)
            for (act in actions) {
                cursorR -= act.width
                placed.add(PlacedTopAction(act, Rect(cursorR, barY + 6, act.width, 18)))
                cursorR -= gap
            }
            return TopBarLayout(
                backRect = backRect,
                titleX = titleX,
                visibleActions = placed,
                overflowActions = emptyList(),
                overflowButtonRect = null
            )
        }

        val overflowRect = Rect(rightEdge - overflowButtonWidth, barY + 6, overflowButtonWidth, 18)
        var cursorR = overflowRect.x - gap
        val placed = ArrayList<PlacedTopAction>()
        val overflow = ArrayList<TopActionSpec>()
        for (act in actions) {
            if (overflow.isEmpty() && cursorR - act.width >= minActionLeft) {
                cursorR -= act.width
                placed.add(PlacedTopAction(act, Rect(cursorR, barY + 6, act.width, 18)))
                cursorR -= gap
            } else {
                overflow.add(act)
            }
        }
        return TopBarLayout(
            backRect = backRect,
            titleX = titleX,
            visibleActions = placed,
            overflowActions = overflow,
            overflowButtonRect = overflowRect
        )
    }
}
