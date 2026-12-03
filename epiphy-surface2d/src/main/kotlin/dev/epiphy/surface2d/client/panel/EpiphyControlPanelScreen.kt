// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.surface2d.client.panel

import dev.epiphy.api.bus.BusOperatingMode
import dev.epiphy.api.module.EpiphyModuleRegistry
import dev.epiphy.api.panel.PanelControlItem
import dev.epiphy.api.panel.PanelWorkspaceTab
import dev.epiphy.client.debug.EpiphyRenderPerfReporter
import dev.epiphy.client.util.RenderFaultCircuitBreaker
import dev.epiphy.client.util.withPose
import dev.epiphy.core.EpiphyRuntime
import dev.epiphy.core.debug.HealthCheckItem
import dev.epiphy.core.i18n.BusMessages
import dev.epiphy.core.storage.AtomicJsonStore
import dev.epiphy.surface2d.client.hook.GuiInterceptionHooks
import dev.epiphy.surface2d.client.scene.Surface2DClientEngine
import dev.epiphy.surface2d.common.Surface2DFrameEnvelope
import dev.epiphy.surface2d.common.SurfaceAction
import dev.epiphy.surface2d.common.SurfaceLifeMode
import dev.epiphy.surface2d.common.TextOutlineMode
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import org.lwjgl.glfw.GLFW
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Epiphy 系统控制台主界面（瑞士工程印刷排版 ×《星空》NASA 朋克设计语言）。
 *
 * 工作机制与已知边界：
 * 1. 采用单一顶部深墨控制台栏（`CONSOLE` 横向页签 + 右下 `45°` 斜切宇航橙选中滑块 + 群星四色遥测细横带）与暖灰白月表纸页双栏排版，
 *    消除多重冗余侧栏与杂乱缩写；
 * 2. 交互动效由 [PanelMotionController]（复用 `TrackInterpolator`）统一驱动：界面切入、方向性切页滑入、快捷跳转目标聚焦脉冲、
 *    按钮悬停/按压反馈、连体分段滑块与双色矩形拨片位移；
 * 3. EOM 与宿主类 Mixin 检查通过 [TopologyGraphRenderer] 渲染真实的可视化节点连线与方向箭头原理图；
 * 4. 已知边界：`render()` 循环严格保持纯读取幂等，嵌套裁剪经 [ScissorStack] 配对恢复，四大工作区各自挂载独立 [RenderFaultCircuitBreaker]；
 *    关闭界面时自动清理本地 `epiphy_panel_preview` 试播图层并丢弃未保存的草稿变更。
 */
class EpiphyControlPanelScreen @JvmOverloads constructor(
    private val parent: Screen?,
    private val initialFocusSectionId: String? = null,
    private val initialTab: PanelWorkspaceTab? = null
) : Screen(BusMessages.ui("epiphy_surface2d.panel.title")) {

    companion object {
        const val PREVIEW_NAMESPACE: String = "epiphy_panel_preview"
    }

    private class HitRegion(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val widgetId: String? = null,
        val tooltipKey: String? = null,
        val tooltipArgs: List<Any> = emptyList(),
        val rawTooltipText: String? = null,
        val enabled: Boolean = true,
        val onClick: () -> Unit
    ) {
        fun contains(mx: Double, my: Double): Boolean =
            mx >= x && mx < (x + w) && my >= y && my < (y + h)
    }

    private class DragSliderRegion(
        val id: String,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val enabled: Boolean,
        val onNormalizedChange: (Double) -> Unit
    ) {
        fun contains(mx: Double, my: Double): Boolean =
            mx >= x && mx < (x + w) && my >= y && my < (y + h)

        fun applyMouseX(mx: Double) {
            if (!enabled || w <= 2) return
            val norm = ((mx - x) / w.toDouble()).coerceIn(0.0, 1.0)
            onNormalizedChange(norm)
        }
    }

    private val viewModel = ControlPanelViewModel()
    private val motion = PanelMotionController()
    private val scissorStack = ScissorStack()

    private val overviewBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Overview", 3)
    private val controlsBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Controls", 3)
    private val eomBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Topology", 3)
    private val debugBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Telemetry", 3)

    private val hitRegions = ArrayList<HitRegion>(128)
    private val sliderRegions = ArrayList<DragSliderRegion>(12)
    private var activeDragSliderId: String? = null
    private var searchInputFocused: Boolean = false

    private var targetScrollY: Double = 0.0
    private var measuredContentHeight: Int = 0
    private var topologyListScrollY: Double = 0.0
    private var topologyListMaxScroll: Double = 0.0
    private var cachedTopologyListBounds: IntArray = intArrayOf(0, 0, 0, 0)

    private var activeTabTargetX: Double = 0.0
    private var activeTabTargetW: Double = 72.0

    private var cachedHealthChecks: List<HealthCheckItem> = emptyList()
    private var initializedOnce: Boolean = false

    override fun init() {
        super.init()
        if (!initializedOnce) {
            initializedOnce = true
            viewModel.initializeSession(initialFocusSectionId, initialTab)
            refreshCachedHealthChecks()
            motion.triggerScreenEntrance()
            motion.triggerTabTransition(direction = 1, snapScrollZero = true)
        }
    }

    private fun shellWidth(): Int = (this.width - 20).coerceIn(320, 700)
    private fun shellHeight(): Int = (this.height - 16).coerceIn(220, 440)
    private fun shellX(): Int = max(10, (this.width - shellWidth()) / 2)
    private fun shellY(): Int = max(8, (this.height - shellHeight()) / 2)

    private fun viewportHeight(): Int =
        max(90, shellHeight() - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.RIBBON_HEIGHT - PanelTheme.FOOTER_HEIGHT - 1)

    private fun maxScrollY(): Double = max(0, measuredContentHeight - viewportHeight() + 14).toDouble()

    private fun clampScroll() {
        targetScrollY = targetScrollY.coerceIn(0.0, maxScrollY())
        topologyListScrollY = topologyListScrollY.coerceIn(0.0, topologyListMaxScroll)
    }

    private fun switchWorkspace(tab: PanelWorkspaceTab, focusKey: String? = null) {
        val prevOrd = viewModel.activeTab.ordinal
        val nextOrd = tab.ordinal
        if (viewModel.activeTab != tab) {
            viewModel.switchTab(tab)
            searchInputFocused = false
            targetScrollY = 0.0
            motion.triggerTabTransition(direction = if (nextOrd >= prevOrd) 1 else -1, snapScrollZero = true)
            if (tab == PanelWorkspaceTab.DEBUG_WORKBENCH || tab == PanelWorkspaceTab.OVERVIEW_GUIDE) {
                refreshCachedHealthChecks()
            }
        }
        if (focusKey != null) {
            motion.triggerGuidedFocus(focusKey)
        }
    }

    private fun refreshCachedHealthChecks() {
        cachedHealthChecks = runCatching {
            EpiphyRuntime.ensureInitialized()
            EpiphyRuntime.debugHub.collectAllHealthChecks()
        }.getOrDefault(emptyList())
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        viewModel.expireToastIfElapsed()
        hitRegions.clear()
        sliderRegions.clear()
        cachedTopologyListBounds = intArrayOf(0, 0, 0, 0)

        val sx = shellX()
        val syBase = shellY()
        val sw = shellWidth()
        val sh = shellHeight()

        clampScroll()
        motion.stepFrame(
            nowNanos = System.nanoTime(),
            targetTabX = activeTabTargetX,
            targetTabW = activeTabTargetW,
            targetScrollY = targetScrollY,
            toastVisible = viewModel.activeToast != null,
            inspectorVisible = viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY
        )

        val openProgress = motion.currentScreenOpen()
        val enterOffsetY = ((1f - openProgress) * 8f).roundToInt()
        val sy = syBase + enterOffsetY
        val vx = sx + 1
        val vy = sy + PanelTheme.TOP_BAR_HEIGHT + PanelTheme.RIBBON_HEIGHT
        val vw = max(160, sw - 2)
        val vh = max(90, sh - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.RIBBON_HEIGHT - PanelTheme.FOOTER_HEIGHT - 1)

        // 1. 全屏半透明暗遮罩 + 月表羊皮纸主画布 + 1px 碳素外框
        guiGraphics.fill(0, 0, this.width, this.height, PanelTheme.withAlpha(PanelTheme.BG_SCREEN_SCRIM, openProgress))
        guiGraphics.fill(sx, sy, sx + sw, sy + sh, PanelTheme.PAPER_CANVAS)
        PanelTheme.drawOutline(guiGraphics, sx, sy, sw, sh, PanelTheme.LINE_SHELL_OUTER)

        // 2. 顶部碳素墨黑 CONSOLE 导航栏 + 群星四色遥测细横带
        renderTopConsoleBar(guiGraphics, sx, sy, sw, mouseX, mouseY)
        PanelTheme.drawConstellationRibbon(guiGraphics, sx + 1, sy + PanelTheme.TOP_BAR_HEIGHT, sw - 2, PanelTheme.RIBBON_HEIGHT)

        // 3. 主工作区视口（配对裁剪 + 低对比度星图轨道底纹 + 方向性切页滑入）
        scissorStack.push(guiGraphics, vx, vy, vw, vh)
        try {
            PanelTheme.drawOrbitalBackdrop(guiGraphics, vx, vy, vw, vh, motion.ageSeconds)

            val scrollInt = motion.currentScrollY().roundToInt()
            val slideX = motion.currentPageSlideX().roundToInt()
            val contentStartX = vx + PanelTheme.OUTER_PAD + slideX
            val contentStartY = vy + 12 - scrollInt
            val contentW = max(100, vw - PanelTheme.OUTER_PAD * 2)

            measuredContentHeight = when (viewModel.activeTab) {
                PanelWorkspaceTab.OVERVIEW_GUIDE -> renderSubViewGuarded(
                    guiGraphics, overviewBreaker, vx, vy, vw, mouseX, mouseY
                ) {
                    renderOverviewPage(guiGraphics, contentStartX, contentStartY, contentW, vh, mouseX, mouseY)
                }

                PanelWorkspaceTab.MODULE_CONTROLS -> renderSubViewGuarded(
                    guiGraphics, controlsBreaker, vx, vy, vw, mouseX, mouseY
                ) {
                    renderModuleSettingsPage(guiGraphics, contentStartX, contentStartY, contentW, mouseX, mouseY)
                }

                PanelWorkspaceTab.EOM_TOPOLOGY -> renderSubViewGuarded(
                    guiGraphics, eomBreaker, vx, vy, vw, mouseX, mouseY
                ) {
                    renderTopologyPage(guiGraphics, vx + 10 + slideX, vy + 8, vw - 20, vh - 14, mouseX, mouseY)
                }

                PanelWorkspaceTab.DEBUG_WORKBENCH -> renderSubViewGuarded(
                    guiGraphics, debugBreaker, vx, vy, vw, mouseX, mouseY
                ) {
                    renderTelemetryAndStagePage(guiGraphics, contentStartX, contentStartY, contentW, mouseX, mouseY)
                }
            }

            // 右侧细滚动位置指示线（仅当内容超出视口高度时显示）
            val maxScr = maxScrollY()
            if (maxScr > 2.0 && viewModel.activeTab != PanelWorkspaceTab.EOM_TOPOLOGY) {
                val trackX = vx + vw - 4
                val trackY = vy + 6
                val trackH = vh - 12
                guiGraphics.fill(trackX, trackY, trackX + 2, trackY + trackH, PanelTheme.LINE_HAIRLINE)
                val thumbH = max(18, (trackH * (vh.toDouble() / max(1, measuredContentHeight))).roundToInt()).coerceAtMost(trackH)
                val ratio = (motion.currentScrollY() / maxScr).coerceIn(0.0, 1.0)
                val thumbY = trackY + ((trackH - thumbH) * ratio).roundToInt()
                guiGraphics.fill(trackX, thumbY, trackX + 2, thumbY + thumbH, PanelTheme.INK_CONSOLE)
            }
        } finally {
            scissorStack.pop(guiGraphics)
        }

        // 4. 底部操作状态栏 + 浮动操作反馈横幅 + 悬停补充说明浮窗
        renderFooterBar(guiGraphics, sx + 1, sy + sh - PanelTheme.FOOTER_HEIGHT - 1, sw - 2, PanelTheme.FOOTER_HEIGHT, mouseX, mouseY)
        renderToastBannerIfActive(guiGraphics, sx, sy + sh - PanelTheme.FOOTER_HEIGHT - 28, sw)
        renderHoveredTooltip(guiGraphics, mouseX, mouseY)
    }

    private fun renderTopConsoleBar(
        g: GuiGraphics,
        sx: Int,
        sy: Int,
        sw: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val barX = sx + 1
        val barY = sy + 1
        val barW = sw - 2
        val barH = PanelTheme.TOP_BAR_HEIGHT - 1
        g.fill(barX, barY, barX + barW, barY + barH, PanelTheme.INK_CONSOLE)

        // 左侧斜切宇航橙徽标 + CONSOLE 字标
        val logoX = barX + 10
        val logoY = barY + (barH - 20) / 2
        PanelTheme.drawChamferedBox(g, logoX, logoY, 20, 20, chamferBottomRight = 5, fillColor = PanelTheme.ACCENT_ORANGE)
        g.drawString(screenFont, "E", logoX + 7, logoY + 6, PanelTheme.INK_CONSOLE, false)
        g.drawString(screenFont, "CONSOLE", logoX + 26, barY + (barH - 8) / 2, PanelTheme.TEXT_ON_DARK, false)

        val tabsStartX = logoX + 26 + screenFont.width("CONSOLE") + 16
        val tabs = listOf(
            Triple(PanelWorkspaceTab.OVERVIEW_GUIDE, "epiphy_surface2d.panel.tab.overview", "OVERVIEW"),
            Triple(PanelWorkspaceTab.MODULE_CONTROLS, "epiphy_surface2d.panel.tab.controls", "CONFIG"),
            Triple(PanelWorkspaceTab.EOM_TOPOLOGY, "epiphy_surface2d.panel.tab.eom", "TOPOLOGY"),
            Triple(PanelWorkspaceTab.DEBUG_WORKBENCH, "epiphy_surface2d.panel.tab.debug", "DEBUG")
        )

        data class TabSlot(
            val tab: PanelWorkspaceTab,
            val label: String,
            val subCode: String,
            val tooltipKey: String,
            val x: Int,
            val w: Int
        )
        val slots = ArrayList<TabSlot>(4)
        var cursorX: Int = tabsStartX
        val compactTabs = sw < 500
        for ((tabEnum, key, engSub) in tabs) {
            val label = tr(key)
            val labelW = screenFont.width(label)
            val subW = if (compactTabs) 0 else (screenFont.width(engSub) * 0.68f).roundToInt()
            val slotW = max(labelW, subW) + (if (compactTabs) 18 else 24)
            slots.add(TabSlot(tabEnum, label, engSub, "$key.tooltip", cursorX, slotW))
            if (viewModel.activeTab == tabEnum) {
                activeTabTargetX = cursorX.toDouble()
                activeTabTargetW = slotW.toDouble()
            }
            cursorX += slotW + 2
        }

        // 绘制平滑横移的宇航橙右下 45° 斜切选中块
        val animX = motion.currentTabCursorX(activeTabTargetX.toFloat()).roundToInt()
        val animW = motion.currentTabCursorW(activeTabTargetW.toFloat()).roundToInt().coerceAtLeast(36)
        PanelTheme.drawChamferedBox(
            g = g,
            x = animX,
            y = barY,
            w = animW,
            h = barH,
            chamferBottomRight = 7,
            fillColor = PanelTheme.ACCENT_ORANGE
        )

        for (slot in slots) {
            val isSel = viewModel.activeTab == slot.tab
            val hovered = mouseX >= slot.x && mouseX < slot.x + slot.w && mouseY >= barY && mouseY < barY + barH
            val hv = motion.widgetHover("top.tab.${slot.tab.name}", hovered)

            if (!isSel && hv > 0.02f) {
                val underlineW = ((slot.w - 14) * hv).roundToInt()
                if (underlineW > 2) {
                    g.fill(slot.x + 7, barY + barH - 2, slot.x + 7 + underlineW, barY + barH, PanelTheme.TEXT_ON_DARK)
                }
            }

            val mainColor = if (isSel) {
                PanelTheme.INK_CONSOLE
            } else {
                PanelTheme.lerpArgb(PanelTheme.TEXT_ON_DARK_DIM, PanelTheme.TEXT_ON_DARK, hv)
            }
            if (compactTabs) {
                g.drawString(screenFont, slot.label, slot.x + 9, barY + (barH - 8) / 2, mainColor, false)
            } else {
                g.drawString(screenFont, slot.label, slot.x + 10, barY + 6, mainColor, false)
                val subCol = if (isSel) {
                    PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, 0.78f)
                } else {
                    PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK_DIM, 0.75f)
                }
                g.pose().withPose {
                    translate((slot.x + 10).toDouble(), (barY + 19).toDouble(), 0.0)
                    scale(0.68f, 0.68f, 1f)
                    g.drawString(screenFont, slot.subCode, 0, 0, subCol, false)
                }
            }

            hitRegions.add(
                HitRegion(
                    x = slot.x,
                    y = barY,
                    w = slot.w,
                    h = barH,
                    widgetId = "top.tab.${slot.tab.name}",
                    tooltipKey = slot.tooltipKey
                ) {
                    switchWorkspace(slot.tab)
                }
            )
        }

        // 右侧：浅灰斜切关闭按钮 + 干净中文运行模式徽章
        val closeLabel = tr("epiphy_surface2d.panel.closeBtn")
        val closeW = screenFont.width(closeLabel) + 16
        val closeH = 20
        val closeX = barX + barW - closeW - 8
        val closeY = barY + (barH - closeH) / 2
        val closeHovered = mouseX >= closeX && mouseX < closeX + closeW && mouseY >= closeY && mouseY < closeY + closeH
        val closeHv = motion.widgetHover("top.close", closeHovered)
        val closePress = (motion.widgetPress("top.close") * 1f).roundToInt()
        val closeBg = PanelTheme.lerpArgb(PanelTheme.PAPER_SUBPANEL, PanelTheme.ACCENT_ORANGE, closeHv * 0.85f)
        val closeFg = if (closeHv > 0.5f) PanelTheme.TEXT_ON_DARK else PanelTheme.INK_CONSOLE
        PanelTheme.drawChamferedBox(g, closeX, closeY + closePress, closeW, closeH, chamferBottomRight = 5, fillColor = closeBg)
        g.drawString(screenFont, closeLabel, closeX + 8, closeY + closePress + 6, closeFg, false)
        hitRegions.add(HitRegion(closeX, closeY, closeW, closeH, widgetId = "top.close") { onClose() })

        val mode = viewModel.operatingMode
        val modeShortKey = when (mode) {
            BusOperatingMode.GOVERNED_CORE_BUS -> "epiphy_surface2d.panel.modeShort.governed"
            BusOperatingMode.PASSTHROUGH_CORE_LITE -> "epiphy_surface2d.panel.modeShort.lite"
            BusOperatingMode.FAULT_QUARANTINED -> "epiphy_surface2d.panel.modeShort.quarantined"
        }
        val modeTooltipKey = when (mode) {
            BusOperatingMode.GOVERNED_CORE_BUS -> "epiphy_surface2d.panel.mode.governed"
            BusOperatingMode.PASSTHROUGH_CORE_LITE -> "epiphy_surface2d.panel.mode.lite"
            BusOperatingMode.FAULT_QUARANTINED -> "epiphy_surface2d.panel.mode.quarantined"
        }
        val modeText = tr(modeShortKey)
        val pillW = screenFont.width(modeText) + 20
        val pillX: Int = closeX - pillW - 8
        if (pillX > cursorX + 4) {
            val pillY = barY + (barH - 18) / 2
            g.fill(pillX, pillY, pillX + pillW, pillY + 18, PanelTheme.INK_CONSOLE_HOVER)
            val dotCol = PanelTheme.modeIndicatorColor(mode)
            g.fill(pillX + 6, pillY + 7, pillX + 10, pillY + 11, dotCol)
            g.drawString(screenFont, modeText, pillX + 14, pillY + 5, PanelTheme.TEXT_ON_DARK_DIM, false)
            hitRegions.add(HitRegion(pillX, pillY, pillW, 18, tooltipKey = modeTooltipKey) {})
        }
    }

    // =========================================================================
    // 页签 1：概览（瑞士双栏工程档案排版，零重复入口，清晰编号跳转）
    // =========================================================================

    private fun renderOverviewPage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        viewportH: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        val screenFont = this.font
        val twoCol = w >= 430
        val colGap = 12
        val leftW = if (twoCol) ((w - colGap) * 0.56f).roundToInt() else w
        val rightW = if (twoCol) (w - colGap - leftW) else w
        val rightX = if (twoCol) (x + leftW + colGap) else x

        var ly = y
        // 1. 顶部档案微标 + 大标题 + 简洁说明
        g.drawString(screenFont, "// SYSTEM ARCHIVE · EPIPHY", x, ly, PanelTheme.TEXT_CAPTION, false)
        ly += 13
        val heroTitle = tr("epiphy_surface2d.panel.overview.heroTitle")
        g.pose().withPose {
            translate(x.toDouble(), ly.toDouble(), 0.0)
            scale(1.32f, 1.32f, 1f)
            g.drawString(screenFont, heroTitle, 0, 0, PanelTheme.TEXT_INK, false)
        }
        ly += 18
        val heroSub = ellipsize(tr("epiphy_surface2d.panel.overview.heroSub"), leftW)
        g.drawString(screenFont, heroSub, x, ly, PanelTheme.TEXT_BODY, false)
        ly += 16

        // 2. 关键状态大号数字读数卡
        val statCardH = 58
        PanelTheme.drawEditorialSheet(g, x, ly, leftW, statCardH, hatchOffsetShadow = true)
        g.drawString(
            screenFont,
            "// ${tr("epiphy_surface2d.panel.overview.statHeader")}",
            x + 10,
            ly + 8,
            PanelTheme.TEXT_CAPTION,
            false
        )

        val modCount = "${EpiphyModuleRegistry.snapshotAll().size}"
        val eomSnap = viewModel.eomSnapshot
        val slotRatio = "${eomSnap.activeSlotCount()}/${eomSnap.totalManagedNodes()}"
        val overlayCount = "${Surface2DClientEngine.activeCount()}"

        data class StatCell(val valueText: String, val caption: String, val highlightWarn: Boolean)
        val statCells = listOf(
            StatCell(modCount, tr("epiphy_surface2d.panel.overview.statModules"), false),
            StatCell(slotRatio, tr("epiphy_surface2d.panel.overview.statSlots"), eomSnap.bypassedOrTrippedCount() > 0),
            StatCell(overlayCount, tr("epiphy_surface2d.panel.overview.statOverlays"), false)
        )
        val cellW = (leftW - 20) / 3
        for ((idx, cell) in statCells.withIndex()) {
            val cx = x + 10 + idx * cellW
            if (idx > 0) {
                g.fill(cx - 4, ly + 20, cx - 3, ly + statCardH - 8, PanelTheme.LINE_HAIRLINE)
            }
            val numCol = if (cell.highlightWarn) PanelTheme.ACCENT_ORANGE else PanelTheme.TEXT_INK
            g.pose().withPose {
                translate(cx.toDouble(), (ly + 21).toDouble(), 0.0)
                scale(1.45f, 1.45f, 1f)
                g.drawString(screenFont, cell.valueText, 0, 0, numCol, false)
            }
            g.drawString(screenFont, ellipsize(cell.caption, cellW - 6), cx, ly + 41, PanelTheme.TEXT_CAPTION, false)
        }
        ly += statCardH + 14

        // 3. 编号快捷操作索引
        renderSectionDividerWithHatch(g, x, ly, leftW, tr("epiphy_surface2d.panel.overview.quickHeader"))
        ly += 16

        data class QuickEntry(
            val code: String,
            val titleKey: String,
            val subKey: String,
            val onJump: () -> Unit
        )
        val entries = listOf(
            QuickEntry(
                code = "No.01",
                titleKey = "epiphy_surface2d.panel.overview.quick1.title",
                subKey = "epiphy_surface2d.panel.overview.quick1.sub",
                onJump = { switchWorkspace(PanelWorkspaceTab.MODULE_CONTROLS, focusKey = "controls.card") }
            ),
            QuickEntry(
                code = "No.02",
                titleKey = "epiphy_surface2d.panel.overview.quick2.title",
                subKey = "epiphy_surface2d.panel.overview.quick2.sub",
                onJump = { switchWorkspace(PanelWorkspaceTab.EOM_TOPOLOGY, focusKey = "topology.canvas") }
            ),
            QuickEntry(
                code = "No.03",
                titleKey = "epiphy_surface2d.panel.overview.quick3.title",
                subKey = "epiphy_surface2d.panel.overview.quick3.sub",
                onJump = { switchWorkspace(PanelWorkspaceTab.DEBUG_WORKBENCH, focusKey = "debug.stage") }
            )
        )

        val rowH = 34
        for (entry in entries) {
            val hovered = mouseX >= x && mouseX < x + leftW && mouseY >= ly && mouseY < ly + rowH
            val hv = motion.widgetHover("ov.${entry.code}", hovered)
            val press = (motion.widgetPress("ov.${entry.code}") * 1f).roundToInt()

            val rowBg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_CARD_HOVER, hv)
            val rowBorder = PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.INK_CONSOLE, hv * 0.75f)
            g.fill(x, ly + press, x + leftW, ly + press + rowH, rowBg)
            PanelTheme.drawOutline(g, x, ly + press, leftW, rowH, rowBorder)

            val tagBg = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, hv)
            val tagW = PanelTheme.drawNumberTag(g, screenFont, entry.code, x + 7, ly + press + 5, bgColor = tagBg)
            val textX = x + 7 + tagW + 7
            val maxTextW = leftW - (tagW + 30)
            g.drawString(
                screenFont,
                ellipsize(tr(entry.titleKey), maxTextW),
                textX,
                ly + press + 5,
                PanelTheme.TEXT_INK,
                false
            )
            g.drawString(
                screenFont,
                ellipsize(tr(entry.subKey), maxTextW + 8),
                textX,
                ly + press + 19,
                PanelTheme.TEXT_CAPTION,
                false
            )

            val arrowShift = (hv * 3f).roundToInt()
            val arrowCol = PanelTheme.lerpArgb(PanelTheme.TEXT_CAPTION, PanelTheme.ACCENT_ORANGE, hv)
            g.drawString(screenFont, "▸", x + leftW - 13 + arrowShift, ly + press + 12, arrowCol, false)

            hitRegions.add(
                HitRegion(x, ly, leftW, rowH, widgetId = "ov.${entry.code}", onClick = entry.onJump)
            )
            ly += rowH + 6
        }

        // 4. 右栏：子系统健康自检摘要卡 + 本阶段已接入底座清单卡
        var ry = if (twoCol) y else (ly + 8)
        val totalChecks = cachedHealthChecks.size
        val passedChecks = cachedHealthChecks.count { it.ok }
        val failedChecks = totalChecks - passedChecks

        val visibleChecks = cachedHealthChecks.sortedBy { it.ok }.take(4)
        val healthCardH = 44 + max(1, visibleChecks.size) * 16
        PanelTheme.drawEditorialSheet(
            g = g,
            x = rightX,
            y = ry,
            w = rightW,
            h = healthCardH,
            anchorColor = if (failedChecks == 0) PanelTheme.INK_CONSOLE else PanelTheme.ACCENT_ORANGE
        )
        g.drawString(
            screenFont,
            tr("epiphy_surface2d.panel.overview.healthCardTitle"),
            rightX + 10,
            ry + 8,
            PanelTheme.TEXT_INK,
            false
        )

        val recheckLabel = tr("epiphy_surface2d.panel.debug.runHealthBtn")
        val recheckW = screenFont.width(recheckLabel) + 12
        drawInteractiveChamferButton(
            g = g,
            id = "ov.recheck",
            label = recheckLabel,
            x = rightX + rightW - recheckW - 8,
            y = ry + 6,
            w = recheckW,
            h = 15,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false
        ) {
            refreshCachedHealthChecks()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.healthChecked")
        }

        val statusSummary = if (failedChecks == 0) {
            tr("epiphy_surface2d.panel.overview.healthAllPass", passedChecks, totalChecks)
        } else {
            tr("epiphy_surface2d.panel.overview.healthHasIssue", failedChecks)
        }
        val summaryCol = if (failedChecks == 0) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER
        g.drawString(screenFont, ellipsize(statusSummary, rightW - 20), rightX + 10, ry + 23, summaryCol, false)
        g.fill(rightX + 10, ry + 35, rightX + rightW - 10, ry + 36, PanelTheme.LINE_HAIRLINE)

        var checkY = ry + 40
        for (hc in visibleChecks) {
            val dot = if (hc.ok) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER
            g.fill(rightX + 10, checkY + 2, rightX + 14, checkY + 6, dot)
            val label = ellipsize("${hc.providerId} · ${hc.checkName}", rightW - 28)
            g.drawString(screenFont, label, rightX + 18, checkY, PanelTheme.TEXT_BODY, false)
            hitRegions.add(HitRegion(rightX + 8, checkY - 1, rightW - 16, 13, rawTooltipText = hc.detail) {})
            checkY += 15
        }
        ry += healthCardH + 10

        val domainCardH = 84
        PanelTheme.drawEditorialSheet(g, rightX, ry, rightW, domainCardH)
        g.drawString(
            screenFont,
            tr("epiphy_surface2d.panel.overview.wiredCardTitle"),
            rightX + 10,
            ry + 8,
            PanelTheme.TEXT_INK,
            false
        )
        g.fill(rightX + 10, ry + 21, rightX + rightW - 10, ry + 22, PanelTheme.LINE_HAIRLINE)

        val domainRows: List<Pair<String, String>> = listOf(
            Pair(
                tr("epiphy_surface2d.panel.overview.domainCore"),
                tr("epiphy_surface2d.panel.overview.stateReady")
            ),
            Pair(
                tr("epiphy_surface2d.panel.overview.domainEom"),
                tr("epiphy_surface2d.panel.overview.stateSlots", eomSnap.activeSlotCount(), eomSnap.totalManagedNodes())
            ),
            Pair(
                tr("epiphy_surface2d.panel.overview.domainS2d"),
                tr("epiphy_surface2d.panel.overview.stateReady")
            )
        )
        var dy = ry + 27
        for ((dName, dState) in domainRows) {
            g.fill(rightX + 10, dy + 3, rightX + 14, dy + 7, PanelTheme.STATE_OK)
            val stateW = screenFont.width(dState)
            g.drawString(screenFont, ellipsize(dName, rightW - stateW - 30), rightX + 18, dy, PanelTheme.TEXT_BODY, false)
            g.drawString(screenFont, dState, rightX + rightW - stateW - 10, dy, PanelTheme.TEXT_CAPTION, false)
            dy += 18
        }
        ry += domainCardH

        return max(max(ly, ry) - y + 10, viewportH - 16)
    }

    // =========================================================================
    // 页签 2：组件设置（连体分段模块条 + 标题下置说明 + 动画拨片与分段器）
    // =========================================================================

    private fun renderModuleSettingsPage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        var cy = y
        val sections = viewModel.activeSections
        if (sections.isEmpty()) {
            g.drawString(this.font, tr("epiphy_surface2d.panel.controls.empty"), x, cy + 12, PanelTheme.TEXT_BODY, false)
            return 60
        }

        val activeSec = viewModel.currentSection() ?: sections.first()
        val allControls = activeSec.buildControls()
        val statBadges = allControls.filterIsInstance<PanelControlItem.StatBadge>()
        val editableControls = allControls.filter { it !is PanelControlItem.StatBadge && it !is PanelControlItem.ActionTrigger }
        val actionControls = allControls.filterIsInstance<PanelControlItem.ActionTrigger>()

        g.drawString(this.font, "// CONFIG", x, cy, PanelTheme.TEXT_CAPTION, false)
        cy += 12

        val segW = min(w, max(190, sections.size * 116))
        val selectedSecIdx = sections.indexOfFirst { it.sectionId.equals(activeSec.sectionId, ignoreCase = true) }.coerceAtLeast(0)
        renderSegmentedSelector(
            g = g,
            controlId = "controls.moduleSeg",
            x = x,
            y = cy,
            w = segW,
            h = 22,
            labels = sections.map { tr(it.titleKey) },
            selectedIndex = selectedSecIdx,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { nextIdx ->
            val target = sections.getOrNull(nextIdx)
            if (target != null) {
                viewModel.selectSection(target.sectionId)
                targetScrollY = 0.0
                motion.snapScrollTo(0.0)
            }
        }

        if (statBadges.isNotEmpty() && w - segW > 110) {
            var rx = x + w
            for (badge in statBadges.asReversed()) {
                val txt = "${tr(badge.labelKey)}: ${badge.valueSupplier()}"
                val tw = this.font.width(txt) + 12
                rx -= tw
                if (rx <= x + segW + 8) break
                g.fill(rx, cy + 2, rx + tw, cy + 20, PanelTheme.PAPER_CARD)
                PanelTheme.drawOutline(g, rx, cy + 2, tw, 18, PanelTheme.LINE_CARD_BORDER)
                g.drawString(this.font, txt, rx + 6, cy + 7, PanelTheme.TEXT_BODY, false)
                hitRegions.add(HitRegion(rx, cy + 2, tw, 18, tooltipKey = badge.tooltipKey) {})
                rx -= 6
            }
        }
        cy += 28

        val subKey = activeSec.subtitleKey
        if (!subKey.isNullOrEmpty()) {
            g.drawString(
                this.font,
                ellipsize(tr(subKey), w),
                x,
                cy,
                PanelTheme.TEXT_CAPTION,
                false
            )
            cy += 14
        }

        val rowHeight = 36
        val sheetH = max(44, editableControls.size * rowHeight + 12)
        val focusAmt = motion.focusHighlightAmount("controls.card")
        val cardBorder = PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, focusAmt)
        PanelTheme.drawEditorialSheet(
            g = g,
            x = x,
            y = cy,
            w = w,
            h = sheetH,
            borderColor = cardBorder,
            anchorColor = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, focusAmt)
        )

        val locked = viewModel.isReadOnlyLocked
        var rowY = cy + 6
        for ((idx, item) in editableControls.withIndex()) {
            if (idx > 0) {
                g.fill(x + 12, rowY, x + w - 12, rowY + 1, PanelTheme.LINE_HAIRLINE)
            }
            renderSettingRow(g, x + 12, rowY, w - 24, rowHeight, item, locked, mouseX, mouseY)
            rowY += rowHeight
        }
        cy += sheetH + 12

        if (actionControls.isNotEmpty()) {
            renderSectionDividerWithHatch(g, x, cy, w, tr("epiphy_surface2d.panel.controls.actionsHeader"))
            cy += 15
            for (act in actionControls) {
                val ah = 30
                g.fill(x, cy, x + w, cy + ah, PanelTheme.PAPER_CARD)
                PanelTheme.drawOutline(g, x, cy, w, ah, PanelTheme.LINE_CARD_BORDER)
                val descLine = resolveInlineDesc(act.labelKey, act.tooltipKey)
                val btnText = tr(act.buttonLabelKey)
                val btnW = max(72, this.font.width(btnText) + 20)
                val maxLabelW = w - btnW - 28
                if (descLine != null) {
                    g.drawString(this.font, ellipsize(tr(act.labelKey), maxLabelW), x + 12, cy + 5, PanelTheme.TEXT_INK, false)
                    g.drawString(this.font, ellipsize(descLine, maxLabelW), x + 12, cy + 17, PanelTheme.TEXT_CAPTION, false)
                } else {
                    g.drawString(this.font, ellipsize(tr(act.labelKey), maxLabelW), x + 12, cy + 11, PanelTheme.TEXT_INK, false)
                }

                drawInteractiveChamferButton(
                    g = g,
                    id = "act.${act.id}",
                    label = btnText,
                    x = x + w - btnW - 10,
                    y = cy + 5,
                    w = btnW,
                    h = 20,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    primary = !act.dangerous,
                    dangerStyle = act.dangerous,
                    enabled = !locked || !act.dangerous,
                    tooltipKey = act.tooltipKey ?: "${act.labelKey}.tooltip"
                ) {
                    val fb = runCatching { act.onInvoke() }.getOrElse {
                        dev.epiphy.api.panel.PanelActionFeedback(false, "epiphy.config.button.exportFailed")
                    }
                    viewModel.postFeedback(fb)
                }
                cy += ah + 6
            }
        }

        return cy - y + 10
    }

    private fun renderSettingRow(
        g: GuiGraphics,
        rx: Int,
        ry: Int,
        rw: Int,
        rh: Int,
        item: PanelControlItem,
        locked: Boolean,
        mouseX: Int,
        mouseY: Int
    ) {
        val tooltipKey = item.tooltipKey ?: "${item.labelKey}.tooltip"
        val inlineDesc = resolveInlineDesc(item.labelKey, item.tooltipKey)

        when (item) {
            is PanelControlItem.Toggle -> {
                val maxTextW = rw - 56
                drawTitleWithSubDesc(g, rx, ry, rh, maxTextW, tr(item.labelKey), inlineDesc)
                val curVal = item.getter()
                val swW = 36
                val swH = 16
                val swX = rx + rw - swW
                val swY = ry + (rh - swH) / 2
                renderAnimatedRectToggle(
                    g = g,
                    controlId = item.id,
                    x = swX,
                    y = swY,
                    w = swW,
                    h = swH,
                    value = curVal,
                    enabled = !locked,
                    tooltipKey = tooltipKey,
                    mouseX = mouseX,
                    mouseY = mouseY
                ) {
                    if (viewModel.markDraftMutated()) {
                        item.setter(!curVal)
                    }
                }
            }

            is PanelControlItem.Choice -> {
                val segW = min(rw / 2 + 24, max(136, item.options.size * 44))
                val maxTextW = rw - segW - 12
                drawTitleWithSubDesc(g, rx, ry, rh, maxTextW, tr(item.labelKey), inlineDesc)
                val curId = item.getter()
                val selIdx = item.options.indexOfFirst { it.optionId.equals(curId, ignoreCase = true) }.coerceAtLeast(0)
                renderSegmentedSelector(
                    g = g,
                    controlId = item.id,
                    x = rx + rw - segW,
                    y = ry + (rh - 20) / 2,
                    w = segW,
                    h = 20,
                    labels = item.options.map { tr(it.labelKey) },
                    selectedIndex = selIdx,
                    enabled = !locked,
                    tooltipKey = tooltipKey,
                    mouseX = mouseX,
                    mouseY = mouseY
                ) { nextIdx ->
                    val chosen = item.options.getOrNull(nextIdx)
                    if (chosen != null && viewModel.markDraftMutated()) {
                        item.setter(chosen.optionId)
                    }
                }
            }

            is PanelControlItem.RangeNumber -> {
                val sliderTotalW = min(170, rw / 2)
                val maxTextW = rw - sliderTotalW - 12
                drawTitleWithSubDesc(g, rx, ry, rh, maxTextW, tr(item.labelKey), inlineDesc)

                val curVal = item.getter().coerceIn(item.min, item.max)
                val fmt = "%.${item.decimals.coerceIn(0, 3)}f"
                val valStr = String.format(Locale.ROOT, fmt, curVal) +
                    (if (item.unitSuffix.isEmpty()) "" else " ${item.unitSuffix}")
                val valW = max(44, this.font.width(valStr) + 6)
                val barW = max(56, sliderTotalW - valW - 6)
                val barX = rx + rw - sliderTotalW
                val barY = ry + (rh - 6) / 2

                renderPrecisionSlider(
                    g = g,
                    sliderId = item.id,
                    x = barX,
                    y = barY,
                    w = barW,
                    value = curVal,
                    minVal = item.min,
                    maxVal = item.max,
                    stepVal = item.step,
                    enabled = !locked,
                    valueText = valStr,
                    tooltipKey = tooltipKey,
                    onValueChange = { next ->
                        if (viewModel.markDraftMutated()) {
                            item.setter(next)
                        }
                    }
                )
            }

            else -> Unit
        }
    }

    // =========================================================================
    // 页签 3：注入拓扑（左列清晰中文导航 + 右侧可视化节点连线图 + 底部点击检视条）
    // =========================================================================

    private fun renderTopologyPage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        val topH = 22
        val subModeIdx = if (viewModel.topologySubMode == ControlPanelViewModel.TopologySubMode.EOM_CHAIN) 0 else 1
        val modeSegW = min(210, max(150, w / 3 + 20))
        renderSegmentedSelector(
            g = g,
            controlId = "topo.submode",
            x = x,
            y = y,
            w = modeSegW,
            h = topH,
            labels = listOf(
                tr("epiphy_surface2d.panel.topo.modeEom"),
                tr("epiphy_surface2d.panel.topo.modeMixin")
            ),
            selectedIndex = subModeIdx,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            val nextMode = if (idx == 0) {
                ControlPanelViewModel.TopologySubMode.EOM_CHAIN
            } else {
                ControlPanelViewModel.TopologySubMode.MIXIN_COEXISTENCE
            }
            viewModel.switchTopologySubMode(nextMode)
            topologyListScrollY = 0.0
        }

        val copyLabel = tr("epiphy_surface2d.panel.eom.copyJsonBtn")
        val exportLabel = tr("epiphy_surface2d.panel.eom.exportJsonBtn")
        val refreshLabel = tr("epiphy_surface2d.panel.eom.refreshBtn")
        val copyW = this.font.width(copyLabel) + 12
        val exportW = this.font.width(exportLabel) + 12
        val refreshW = this.font.width(refreshLabel) + 12

        val copyX = x + w - copyW
        val exportX = copyX - exportW - 4
        val refreshX: Int = exportX - refreshW - 4

        drawInteractiveChamferButton(g, "topo.refresh", refreshLabel, refreshX, y + 1, refreshW, 20, mouseX, mouseY, primary = false) {
            viewModel.refreshEomSnapshot()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.eomRefreshed")
        }
        drawInteractiveChamferButton(
            g = g,
            id = "topo.export",
            label = exportLabel,
            x = exportX,
            y = y + 1,
            w = exportW,
            h = 20,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            tooltipKey = "epiphy_surface2d.panel.eom.exportJsonBtn.tooltip"
        ) {
            val outPath = EpiphyRuntime.dataManager.dataRoot.resolve("diagnostics").resolve("eom-inspection-snapshot.json")
            val ok = runCatching {
                AtomicJsonStore.writeRawStringAtomically(outPath, viewModel.exportEomSnapshotJson(), rotateBackup = true)
            }.isSuccess
            viewModel.postToast(ok, if (ok) "epiphy_surface2d.panel.toast.eomExportedOk" else "epiphy.config.button.exportFailed")
        }
        drawInteractiveChamferButton(g, "topo.copy", copyLabel, copyX, y + 1, copyW, 20, mouseX, mouseY, primary = false) {
            Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportEomSnapshotJson()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
        }

        val searchX: Int = x + modeSegW + 6
        val searchW: Int = (refreshX - 6) - searchX
        if (searchW >= 64) {
            g.fill(searchX, y + 1, searchX + searchW, y + 21, PanelTheme.PAPER_INPUT)
            PanelTheme.drawOutline(
                g,
                searchX,
                y + 1,
                searchW,
                20,
                if (searchInputFocused) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_CARD_BORDER
            )
            val query = viewModel.eomFilterQuery
            val cursor = if (searchInputFocused && ((System.currentTimeMillis() / 500L) % 2L == 0L)) "|" else ""
            val shown = if (query.isEmpty() && !searchInputFocused) {
                ellipsize(tr("epiphy_surface2d.panel.eom.searchPlaceholder"), searchW - 12)
            } else {
                ellipsize(query + cursor, searchW - 12)
            }
            val txtCol = if (query.isEmpty() && !searchInputFocused) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_INK
            g.drawString(this.font, shown, searchX + 6, y + 7, txtCol, false)
            hitRegions.add(HitRegion(searchX, y + 1, searchW, 20) { searchInputFocused = true })
        }

        val bodyY = y + topH + 6
        val bodyH = max(80, h - topH - 6)
        val listW = min(166, max(118, (w * 0.28f).roundToInt()))
        val rightX = x + listW + 8
        val rightW = max(140, w - listW - 8)
        val inspectorH = 48
        val canvasH = max(72, bodyH - inspectorH - 6)

        cachedTopologyListBounds = intArrayOf(x, bodyY, listW, bodyH)
        g.fill(x, bodyY, x + listW, bodyY + bodyH, PanelTheme.PAPER_CARD)
        PanelTheme.drawOutline(g, x, bodyY, listW, bodyH, PanelTheme.LINE_CARD_BORDER)
        g.fill(x, bodyY, x + 28, bodyY + 3, PanelTheme.INK_CONSOLE)

        if (viewModel.topologySubMode == ControlPanelViewModel.TopologySubMode.EOM_CHAIN) {
            renderEomTopologyWorkspace(g, x, bodyY, listW, bodyH, rightX, rightW, canvasH, inspectorH, mouseX, mouseY)
        } else {
            renderMixinTopologyWorkspace(g, x, bodyY, listW, bodyH, rightX, rightW, canvasH, inspectorH, mouseX, mouseY)
        }

        return h
    }

    private fun renderEomTopologyWorkspace(
        g: GuiGraphics,
        listX: Int,
        bodyY: Int,
        listW: Int,
        bodyH: Int,
        rightX: Int,
        rightW: Int,
        canvasH: Int,
        inspectorH: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val targets = viewModel.filteredEomTargets()
        val selectedReport = viewModel.currentSelectedEomTarget()

        val itemH = 30
        topologyListMaxScroll = max(0, targets.size * itemH - (bodyH - 8)).toDouble()
        clampScroll()
        val listScrollInt = topologyListScrollY.roundToInt()

        scissorStack.push(g, listX + 1, bodyY + 4, listW - 2, bodyH - 5)
        try {
            if (targets.isEmpty()) {
                g.drawString(
                    this.font,
                    ellipsize(tr("epiphy_surface2d.panel.eom.emptyTargets"), listW - 12),
                    listX + 6,
                    bodyY + 12,
                    PanelTheme.TEXT_CAPTION,
                    false
                )
            } else {
                var iy = bodyY + 4 - listScrollInt
                for (tp in targets) {
                    if (iy + itemH >= bodyY && iy <= bodyY + bodyH) {
                        val isSel = tp.targetPoint() == selectedReport?.targetPoint()
                        val inClipY = mouseY >= max(iy, bodyY + 4) && mouseY < min(iy + itemH, bodyY + bodyH - 1)
                        val hovered = mouseX >= listX && mouseX < listX + listW && inClipY
                        val hv = motion.widgetHover("topo.list.${tp.targetPoint()}", hovered)

                        val bg = when {
                            isSel -> PanelTheme.PAPER_SUBPANEL
                            hv > 0.02f -> PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, hv * 0.6f)
                            else -> PanelTheme.PAPER_CARD
                        }
                        g.fill(listX + 1, iy, listX + listW - 1, iy + itemH - 1, bg)
                        g.fill(listX + 6, iy + itemH - 1, listX + listW - 6, iy + itemH, PanelTheme.LINE_HAIRLINE)
                        if (isSel) {
                            g.fill(listX + 1, iy + 2, listX + 4, iy + itemH - 2, PanelTheme.ACCENT_ORANGE)
                        }

                        val anyTripped = tp.admittedNodes().any { it.isFaultTripped }
                        val anyActive = tp.admittedNodes().any { it.slotActive() }
                        val dotCol = when {
                            anyTripped -> PanelTheme.STATE_DANGER
                            anyActive -> PanelTheme.STATE_OK
                            else -> PanelTheme.TEXT_MUTED
                        }
                        g.fill(listX + 8, iy + 7, listX + 12, iy + 11, dotCol)

                        val title = ellipsize(TopologyGraphRenderer.friendlyTargetTitle(tp.targetPoint()), listW - 20)
                        val sub = ellipsize(TopologyGraphRenderer.shortTechnicalSubtitle(tp.targetPoint()), listW - 20)
                        g.drawString(this.font, title, listX + 15, iy + 4, PanelTheme.TEXT_INK, false)
                        g.drawString(this.font, sub, listX + 15, iy + 16, PanelTheme.TEXT_CAPTION, false)

                        val clickTop = max(iy, bodyY + 4)
                        val clickBottom = min(iy + itemH, bodyY + bodyH - 1)
                        if (clickBottom > clickTop) {
                            hitRegions.add(
                                HitRegion(
                                    x = listX + 1,
                                    y = clickTop,
                                    w = listW - 2,
                                    h = clickBottom - clickTop,
                                    rawTooltipText = tp.targetPoint()
                                ) {
                                    viewModel.selectEomTarget(tp.targetPoint())
                                }
                            )
                        }
                    }
                    iy += itemH
                }
            }
        } finally {
            scissorStack.pop(g)
        }

        if (selectedReport != null) {
            val graphTargets = ArrayList<TopologyGraphRenderer.GraphClickTarget>(8)
            scissorStack.push(g, rightX, bodyY, rightW, canvasH)
            try {
                TopologyGraphRenderer.renderEomChainDiagram(
                    g = g,
                    font = this.font,
                    x = rightX,
                    y = bodyY,
                    w = rightW,
                    h = canvasH,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    report = selectedReport,
                    selectedUnitId = viewModel.selectedEomNodeUnitId,
                    sharedSlotCounter = viewModel::countNodesSharingSlot,
                    motion = motion,
                    readOnlyLocked = viewModel.isReadOnlyLocked,
                    onSelectNode = { unitId -> viewModel.selectEomNode(unitId) },
                    onToggleSlot = { slotId, curActive -> viewModel.toggleFastGateSlot(slotId, curActive) },
                    outTargets = graphTargets
                )
            } finally {
                scissorStack.pop(g)
            }
            for (gt in graphTargets) {
                hitRegions.add(HitRegion(gt.x, gt.y, gt.w, gt.h, rawTooltipText = gt.rawTooltip, onClick = gt.onClick))
            }

            val inspY = bodyY + canvasH + 6
            PanelTheme.drawEditorialSheet(g, rightX, inspY, rightW, inspectorH, anchorColor = PanelTheme.ACCENT_ORANGE)
            val selNode = selectedReport.admittedNodes().firstOrNull { it.unitId() == viewModel.selectedEomNodeUnitId }
                ?: selectedReport.admittedNodes().firstOrNull()
            if (selNode != null) {
                val slotId = selNode.fastGateSlotId()
                val hasFaults = selNode.faultCount() > 0 || selNode.isFaultTripped
                val rightCtrlReserve = if (hasFaults) 152 else 96
                val maxTextW = max(80, rightW - rightCtrlReserve - 16)

                val metaLine = tr(
                    "epiphy_surface2d.panel.topo.inspectorNodeMeta",
                    TopologyGraphRenderer.friendlyOwnerLabel(selNode.owner()),
                    TopologyGraphRenderer.friendlyIntrusivenessLabel(selNode.intrusiveness()),
                    selNode.scope(),
                    slotId,
                    selNode.faultCount(),
                    selNode.faultThreshold()
                )
                val sigLine = "${selNode.mixinClassName().substringAfterLast('.')}#${selNode.methodName()}  (${selNode.unitId()})"
                g.drawString(this.font, ellipsize(metaLine, maxTextW), rightX + 10, inspY + 9, PanelTheme.TEXT_INK, false)
                g.drawString(this.font, ellipsize(sigLine, maxTextW), rightX + 10, inspY + 25, PanelTheme.TEXT_CAPTION, false)

                if (slotId > 0) {
                    val swX = rightX + rightW - 46
                    val swY = inspY + (inspectorH - 16) / 2
                    val swLabel = tr("epiphy_surface2d.panel.topo.toggleSlotLabel")
                    val swLabelW = this.font.width(swLabel)
                    g.drawString(this.font, swLabel, swX - swLabelW - 6, swY + 4, PanelTheme.TEXT_BODY, false)
                    renderAnimatedRectToggle(
                        g = g,
                        controlId = "insp.slot.$slotId",
                        x = swX,
                        y = swY,
                        w = 36,
                        h = 16,
                        value = selNode.slotActive(),
                        enabled = !viewModel.isReadOnlyLocked,
                        mouseX = mouseX,
                        mouseY = mouseY
                    ) {
                        viewModel.toggleFastGateSlot(slotId, selNode.slotActive())
                    }

                    if (hasFaults) {
                        val rstLabel = tr("epiphy_surface2d.panel.topo.resetFaultBtn")
                        val rstW = this.font.width(rstLabel) + 12
                        drawInteractiveChamferButton(
                            g = g,
                            id = "insp.rst.$slotId",
                            label = rstLabel,
                            x = swX - swLabelW - rstW - 14,
                            y = inspY + (inspectorH - 18) / 2,
                            w = rstW,
                            h = 18,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = false,
                            dangerStyle = true,
                            enabled = !viewModel.isReadOnlyLocked
                        ) {
                            viewModel.resetFastGateSlotFaults(slotId)
                        }
                    }
                }
            }
        } else {
            g.fill(rightX, bodyY, rightX + rightW, bodyY + canvasH + inspectorH + 6, PanelTheme.PAPER_TOPO_CANVAS)
            PanelTheme.drawOutline(g, rightX, bodyY, rightW, canvasH + inspectorH + 6, PanelTheme.LINE_CARD_BORDER)
            g.drawString(
                this.font,
                tr("epiphy_surface2d.panel.eom.emptyTargets"),
                rightX + 14,
                bodyY + 20,
                PanelTheme.TEXT_CAPTION,
                false
            )
        }
    }

    private fun renderMixinTopologyWorkspace(
        g: GuiGraphics,
        listX: Int,
        bodyY: Int,
        listW: Int,
        bodyH: Int,
        rightX: Int,
        rightW: Int,
        canvasH: Int,
        inspectorH: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val targets = viewModel.filteredMixinTargets()
        val selectedTarget = viewModel.currentSelectedMixinTarget()

        val itemH = 28
        topologyListMaxScroll = max(0, targets.size * itemH - (bodyH - 8)).toDouble()
        clampScroll()
        val listScrollInt = topologyListScrollY.roundToInt()

        scissorStack.push(g, listX + 1, bodyY + 4, listW - 2, bodyH - 5)
        try {
            if (targets.isEmpty()) {
                g.drawString(
                    this.font,
                    ellipsize(tr("epiphy_surface2d.panel.eom.emptyTargets"), listW - 12),
                    listX + 6,
                    bodyY + 12,
                    PanelTheme.TEXT_CAPTION,
                    false
                )
            } else {
                var iy = bodyY + 4 - listScrollInt
                for (mxItem in targets) {
                    if (iy + itemH >= bodyY && iy <= bodyY + bodyH) {
                        val isSel = mxItem.targetClassName == selectedTarget?.targetClassName
                        val inClipY = mouseY >= max(iy, bodyY + 4) && mouseY < min(iy + itemH, bodyY + bodyH - 1)
                        val hovered = mouseX >= listX && mouseX < listX + listW && inClipY
                        val hv = motion.widgetHover("topo.mxlist.${mxItem.targetClassName}", hovered)

                        val bg = when {
                            isSel -> PanelTheme.PAPER_SUBPANEL
                            hv > 0.02f -> PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.PAPER_SUBPANEL, hv * 0.6f)
                            else -> PanelTheme.PAPER_CARD
                        }
                        g.fill(listX + 1, iy, listX + listW - 1, iy + itemH - 1, bg)
                        g.fill(listX + 6, iy + itemH - 1, listX + listW - 6, iy + itemH, PanelTheme.LINE_HAIRLINE)
                        if (isSel) {
                            g.fill(listX + 1, iy + 2, listX + 4, iy + itemH - 2, PanelTheme.ACCENT_ORANGE)
                        }

                        val dotCol = when {
                            mxItem.targetsProtectedCorePkg -> PanelTheme.STATE_DANGER
                            mxItem.touchesEpiphy -> PanelTheme.ACCENT_ORANGE
                            else -> PanelTheme.TECH_NAVY
                        }
                        g.fill(listX + 8, iy + 6, listX + 12, iy + 10, dotCol)
                        g.drawString(
                            this.font,
                            ellipsize(mxItem.shortClassName, listW - 34),
                            listX + 15,
                            iy + 4,
                            PanelTheme.TEXT_INK,
                            false
                        )
                        g.drawString(
                            this.font,
                            "${mxItem.appliedMixins.size}",
                            listX + listW - 16,
                            iy + 4,
                            PanelTheme.TEXT_CAPTION,
                            false
                        )
                        val pkg = mxItem.targetClassName.substringBeforeLast('.', "")
                        g.drawString(this.font, ellipsize(pkg, listW - 20), listX + 15, iy + 15, PanelTheme.TEXT_CAPTION, false)

                        val clickTop = max(iy, bodyY + 4)
                        val clickBottom = min(iy + itemH, bodyY + bodyH - 1)
                        if (clickBottom > clickTop) {
                            hitRegions.add(
                                HitRegion(
                                    x = listX + 1,
                                    y = clickTop,
                                    w = listW - 2,
                                    h = clickBottom - clickTop,
                                    rawTooltipText = mxItem.targetClassName
                                ) {
                                    viewModel.selectMixinTarget(mxItem.targetClassName)
                                }
                            )
                        }
                    }
                    iy += itemH
                }
            }
        } finally {
            scissorStack.pop(g)
        }

        if (selectedTarget != null) {
            val graphTargets = ArrayList<TopologyGraphRenderer.GraphClickTarget>(8)
            scissorStack.push(g, rightX, bodyY, rightW, canvasH)
            try {
                TopologyGraphRenderer.renderMixinCoexistenceDiagram(
                    g = g,
                    font = this.font,
                    x = rightX,
                    y = bodyY,
                    w = rightW,
                    h = canvasH,
                    mouseX = mouseX,
                    mouseY = mouseY,
                    target = selectedTarget,
                    selectedIndex = viewModel.selectedMixinIndex,
                    motion = motion,
                    onSelectIndex = { idx -> viewModel.selectMixinEntryIndex(idx) },
                    outTargets = graphTargets
                )
            } finally {
                scissorStack.pop(g)
            }
            for (gt in graphTargets) {
                hitRegions.add(HitRegion(gt.x, gt.y, gt.w, gt.h, rawTooltipText = gt.rawTooltip, onClick = gt.onClick))
            }

            val inspY = bodyY + canvasH + 6
            PanelTheme.drawEditorialSheet(g, rightX, inspY, rightW, inspectorH, anchorColor = PanelTheme.TECH_NAVY)
            val snap = viewModel.mixinTopologySnapshot
            val selEntry = selectedTarget.appliedMixins.getOrNull(viewModel.selectedMixinIndex)
                ?: selectedTarget.appliedMixins.firstOrNull()
            if (selEntry != null) {
                val originLabel = if (selEntry.isEpiphyOwned) {
                    tr("epiphy_surface2d.panel.topo.ownerOwn")
                } else {
                    tr("epiphy_surface2d.panel.topo.ownerExternal")
                }
                val metaLine = tr(
                    "epiphy_surface2d.panel.topo.inspectorMixinMeta",
                    selEntry.configName,
                    selEntry.priority,
                    originLabel
                )
                val summaryLine = tr(
                    "epiphy_surface2d.panel.topo.mixinAuditSummary",
                    snap.totalConfigsCount,
                    snap.epiphyTargetsCount,
                    snap.foreignCoreHitsCount
                )
                g.drawString(this.font, ellipsize(metaLine, rightW - 20), rightX + 10, inspY + 9, PanelTheme.TEXT_INK, false)
                g.drawString(
                    this.font,
                    ellipsize("${selEntry.mixinClassName}  ·  $summaryLine", rightW - 20),
                    rightX + 10,
                    inspY + 25,
                    PanelTheme.TEXT_CAPTION,
                    false
                )
            }
        }
    }

    // =========================================================================
    // 页签 4：调试遥测（左栏五元组帧耗时与完整健康自检，右栏 NASA 朋克 2D 动效预览台）
    // =========================================================================

    private fun renderTelemetryAndStagePage(
        g: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        mouseX: Int,
        mouseY: Int
    ): Int {
        val twoCol = w >= 440
        val gap = 12
        val leftW = if (twoCol) ((w - gap) * 0.50f).roundToInt() else w
        val rightW = if (twoCol) (w - gap - leftW) else w
        val rightX = if (twoCol) (x + leftW + gap) else x

        var ly = y
        g.drawString(this.font, "// TELEMETRY & HEALTH", x, ly, PanelTheme.TEXT_CAPTION, false)
        ly += 12

        val snapshots = runCatching {
            EpiphyRenderPerfReporter.snapshotProvidersSorted().map { it.captureSnapshot() }
        }.getOrDefault(emptyList())
        val checks = cachedHealthChecks
        val perfRowsH = if (snapshots.isEmpty() || snapshots.all { it.totalCalls == 0L }) 26 else (snapshots.size * 34 + 6)
        val checksH = max(24, checks.size * 16 + 10)
        val leftCardH = 34 + perfRowsH + 20 + checksH

        PanelTheme.drawEditorialSheet(g, x, ly, leftW, leftCardH)
        g.drawString(
            this.font,
            tr("epiphy_surface2d.panel.debug.telemetryTitle"),
            x + 10,
            ly + 8,
            PanelTheme.TEXT_INK,
            false
        )

        val rstBrkLabel = tr("epiphy_surface2d.panel.debug.resetBreakersBtn")
        val runHcLabel = tr("epiphy_surface2d.panel.debug.runHealthBtn")
        val rstW = this.font.width(rstBrkLabel) + 10
        val hcW = this.font.width(runHcLabel) + 10
        drawInteractiveChamferButton(g, "dbg.rstBrk", rstBrkLabel, x + leftW - rstW - 8, ly + 6, rstW, 15, mouseX, mouseY, primary = false) {
            Surface2DClientEngine.circuitBreaker.reset()
            GuiInterceptionHooks.resetCircuitBreaker()
            overviewBreaker.reset()
            controlsBreaker.reset()
            eomBreaker.reset()
            debugBreaker.reset()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.breakersReset")
        }
        drawInteractiveChamferButton(
            g, "dbg.runHc", runHcLabel, x + leftW - rstW - hcW - 12, ly + 6, hcW, 15, mouseX, mouseY, primary = false
        ) {
            refreshCachedHealthChecks()
            viewModel.postToast(true, "epiphy_surface2d.panel.toast.healthChecked")
        }

        var py = ly + 28
        if (snapshots.isEmpty() || snapshots.all { it.totalCalls == 0L }) {
            g.drawString(
                this.font,
                ellipsize(tr("epiphy_surface2d.panel.debug.noTelemetry"), leftW - 20),
                x + 10,
                py + 4,
                PanelTheme.TEXT_CAPTION,
                false
            )
            py += 26
        } else {
            for (snap in snapshots) {
                g.drawString(this.font, ellipsize(snap.displayLabel, leftW - 20), x + 10, py, PanelTheme.TEXT_INK, false)
                val statTxt = String.format(
                    Locale.ROOT,
                    "Avg %.3f ms · P95 %.3f ms · Max %.3f ms",
                    snap.avgMs,
                    snap.p95Ms,
                    snap.maxMs
                )
                g.drawString(this.font, ellipsize(statTxt, leftW - 20), x + 10, py + 11, PanelTheme.TEXT_CAPTION, false)
                val barW = leftW - 20
                g.fill(x + 10, py + 23, x + 10 + barW, py + 27, PanelTheme.PAPER_SUBPANEL)
                val ratio = (snap.p95Ms / 4.0).coerceIn(0.02, 1.0)
                val fillW = (barW * ratio).roundToInt()
                val barCol = if (snap.p95Ms > 2.5) PanelTheme.ACCENT_ORANGE else PanelTheme.INK_CONSOLE
                g.fill(x + 10, py + 23, x + 10 + fillW, py + 27, barCol)
                py += 34
            }
        }

        renderSectionDividerWithHatch(g, x + 10, py + 2, leftW - 20, tr("epiphy_surface2d.panel.debug.healthHeader"))
        py += 18
        for (hc in checks) {
            val dotCol = if (hc.ok) PanelTheme.STATE_OK else PanelTheme.STATE_DANGER
            g.fill(x + 10, py + 2, x + 14, py + 6, dotCol)
            val txt = ellipsize("${hc.providerId}.${hc.checkName}", leftW - 28)
            g.drawString(
                this.font,
                txt,
                x + 18,
                py,
                if (hc.ok) PanelTheme.TEXT_BODY else PanelTheme.STATE_DANGER,
                false
            )
            hitRegions.add(HitRegion(x + 8, py - 1, leftW - 16, 13, rawTooltipText = hc.detail) {})
            py += 16
        }
        ly += leftCardH

        // --- 右栏：2D 动效实时预览视口 + V7 规范化导出 ---
        var ry = if (twoCol) y else (ly + 12)
        g.drawString(this.font, "// 2D MOTION STAGE", rightX, ry, PanelTheme.TEXT_CAPTION, false)
        ry += 12

        val stageCardH = 216
        val focusStage = motion.focusHighlightAmount("debug.stage")
        PanelTheme.drawEditorialSheet(
            g = g,
            x = rightX,
            y = ry,
            w = rightW,
            h = stageCardH,
            borderColor = PanelTheme.lerpArgb(PanelTheme.LINE_CARD_BORDER, PanelTheme.ACCENT_ORANGE, focusStage),
            anchorColor = PanelTheme.lerpArgb(PanelTheme.INK_CONSOLE, PanelTheme.ACCENT_ORANGE, focusStage)
        )
        g.drawString(
            this.font,
            tr("epiphy_surface2d.panel.debug.sandboxTitle"),
            rightX + 10,
            ry + 8,
            PanelTheme.TEXT_INK,
            false
        )

        val stageX = rightX + 10
        val stageY = ry + 23
        val stageW = rightW - 20
        val stageH = 74
        g.fill(stageX, stageY, stageX + stageW, stageY + stageH, PanelTheme.PAPER_TOPO_CANVAS)
        PanelTheme.drawOutline(g, stageX, stageY, stageW, stageH, PanelTheme.LINE_CARD_BORDER)
        val scx = stageX + stageW / 2
        val scy = stageY + stageH / 2
        g.fill(scx - 6, scy, scx + 7, scy + 1, PanelTheme.LINE_HATCH)
        g.fill(scx, scy - 6, scx + 1, scy + 7, PanelTheme.LINE_HATCH)

        scissorStack.push(g, stageX + 1, stageY + 1, stageW - 2, stageH - 2)
        try {
            motion.renderSandboxPreview(
                graphics = g,
                font = this.font,
                centerX = scx.toFloat(),
                centerY = scy.toFloat(),
                presetIndex = viewModel.sandboxPresetIndex,
                scale = viewModel.sandboxScale.toFloat(),
                angleDeg = viewModel.sandboxAngleDeg.toFloat(),
                shakeMode = viewModel.sandboxShakeMode,
                titleText = tr("epiphy_surface2d.panel.debug.previewHeadline"),
                subText = tr("epiphy_surface2d.panel.debug.previewSubline")
            )
        } finally {
            scissorStack.pop(g)
        }

        var ctrlY = stageY + stageH + 8
        val labelColW = 54
        val ctrlRightW = stageW - labelColW
        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.presetLabel"), stageX, ctrlY + 5, PanelTheme.TEXT_BODY, false)
        renderSegmentedSelector(
            g = g,
            controlId = "dbg.presetSeg",
            x = stageX + labelColW,
            y = ctrlY,
            w = ctrlRightW,
            h = 18,
            labels = listOf(
                tr("epiphy_surface2d.panel.debug.preset1"),
                tr("epiphy_surface2d.panel.debug.preset2"),
                tr("epiphy_surface2d.panel.debug.preset3")
            ),
            selectedIndex = viewModel.sandboxPresetIndex,
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            viewModel.selectSandboxPreset(idx)
            motion.triggerSandboxImpulse(0.8)
        }
        ctrlY += 22

        val shakeModes = listOf("decay", "pulse", "per_char", "none")
        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.shakeLabel"), stageX, ctrlY + 5, PanelTheme.TEXT_BODY, false)
        renderSegmentedSelector(
            g = g,
            controlId = "dbg.shakeSeg",
            x = stageX + labelColW,
            y = ctrlY,
            w = ctrlRightW,
            h = 18,
            labels = listOf(
                tr("epiphy_surface2d.panel.debug.shakeDecay"),
                tr("epiphy_surface2d.panel.debug.shakePulse"),
                tr("epiphy_surface2d.panel.debug.shakeChar"),
                tr("epiphy_surface2d.panel.debug.shakeNone")
            ),
            selectedIndex = shakeModes.indexOf(viewModel.sandboxShakeMode).coerceAtLeast(0),
            enabled = true,
            mouseX = mouseX,
            mouseY = mouseY
        ) { idx ->
            viewModel.selectSandboxShakeMode(shakeModes[idx])
            motion.triggerSandboxImpulse(1.0)
        }
        ctrlY += 23

        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.scaleLabel"), stageX, ctrlY, PanelTheme.TEXT_BODY, false)
        renderPrecisionSlider(
            g = g,
            sliderId = "dbg.scale",
            x = stageX + labelColW,
            y = ctrlY + 1,
            w = max(50, ctrlRightW - 44),
            value = viewModel.sandboxScale,
            minVal = 0.6,
            maxVal = 1.5,
            stepVal = 0.05,
            enabled = true,
            valueText = String.format(Locale.ROOT, "%.2fx", viewModel.sandboxScale),
            onValueChange = viewModel::updateSandboxScale
        )
        ctrlY += 16

        g.drawString(this.font, tr("epiphy_surface2d.panel.debug.angleLabel"), stageX, ctrlY, PanelTheme.TEXT_BODY, false)
        renderPrecisionSlider(
            g = g,
            sliderId = "dbg.angle",
            x = stageX + labelColW,
            y = ctrlY + 1,
            w = max(50, ctrlRightW - 44),
            value = viewModel.sandboxAngleDeg,
            minVal = -25.0,
            maxVal = 25.0,
            stepVal = 1.0,
            enabled = true,
            valueText = String.format(Locale.ROOT, "%.0f°", viewModel.sandboxAngleDeg),
            onValueChange = viewModel::updateSandboxAngle
        )
        ctrlY += 18

        data class StageActionBtn(val id: String, val label: String, val primary: Boolean, val onClick: () -> Unit)
        val btns = listOf(
            StageActionBtn("dbg.pulse", tr("epiphy_surface2d.panel.sandbox.impulseBtn"), false) {
                motion.triggerSandboxImpulse(1.3)
            },
            StageActionBtn("dbg.hud", tr("epiphy_surface2d.panel.sandbox.projectHudBtn"), true) {
                projectLocalPreviewBanner()
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.projectedHud")
            },
            StageActionBtn("dbg.cmd", tr("epiphy_surface2d.panel.sandbox.copyCmdBtn"), false) {
                Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportSandboxFlatCommand()
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            },
            StageActionBtn("dbg.json", tr("epiphy_surface2d.panel.sandbox.copyV7JsonBtn"), false) {
                Minecraft.getInstance().keyboardHandler.clipboard = viewModel.exportSandboxStepJson()
                viewModel.postToast(true, "epiphy_surface2d.panel.toast.copiedClipboard")
            }
        )
        val btnGap = 4
        val eachBtnW = max(36, (stageW - btnGap * 3) / 4)
        for ((bIdx, bSpec) in btns.withIndex()) {
            val bx = stageX + bIdx * (eachBtnW + btnGap)
            drawInteractiveChamferButton(
                g = g,
                id = bSpec.id,
                label = ellipsize(bSpec.label, eachBtnW - 6),
                x = bx,
                y = ctrlY,
                w = eachBtnW,
                h = 19,
                mouseX = mouseX,
                mouseY = mouseY,
                primary = bSpec.primary,
                onClick = bSpec.onClick
            )
        }
        ry += stageCardH

        return max(ly, ry) - y + 10
    }

    // =========================================================================
    // 公共瑞士印刷风格交互控件集
    // =========================================================================

    private fun drawTitleWithSubDesc(
        g: GuiGraphics,
        x: Int,
        y: Int,
        h: Int,
        maxWidth: Int,
        title: String,
        subDesc: String?
    ) {
        if (subDesc != null) {
            g.drawString(this.font, ellipsize(title, maxWidth), x, y + 6, PanelTheme.TEXT_INK, false)
            g.drawString(this.font, ellipsize(subDesc, maxWidth), x, y + 19, PanelTheme.TEXT_CAPTION, false)
        } else {
            g.drawString(this.font, ellipsize(title, maxWidth), x, y + (h - 8) / 2, PanelTheme.TEXT_INK, false)
        }
    }

    private fun resolveInlineDesc(labelKey: String, explicitTooltipKey: String?): String? {
        val key = explicitTooltipKey ?: "$labelKey.tooltip"
        val raw = tr(key)
        if (raw == key || raw.isBlank()) return null
        return raw.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun renderSectionDividerWithHatch(g: GuiGraphics, x: Int, y: Int, w: Int, title: String) {
        g.fill(x, y + 1, x + 3, y + 10, PanelTheme.INK_CONSOLE)
        g.drawString(this.font, title, x + 7, y + 1, PanelTheme.TEXT_INK, false)
        val tw = this.font.width(title)
        val hx = x + tw + 14
        val hw = (x + w) - hx
        if (hw > 16) {
            PanelTheme.drawDiagonalHatch(g, hx, y + 2, hw, 7, PanelTheme.LINE_HATCH, stepPx = 6f)
        }
    }

    private fun renderAnimatedRectToggle(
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
        val hv = motion.widgetHover("tg.hv.$controlId", hovered)
        val prog = motion.toggleProgress(controlId, value)

        val trackBg = PanelTheme.lerpArgb(PanelTheme.PAPER_MUTED_BLOCK, PanelTheme.ACCENT_ORANGE, prog)
        val borderCol = if (hv > 0.1f) PanelTheme.INK_CONSOLE else PanelTheme.LINE_CARD_BORDER
        g.fill(x, y, x + w, y + h, trackBg)
        PanelTheme.drawOutline(g, x, y, w, h, borderCol)

        val pad = 2
        val thumbW = (w - pad * 2) / 2
        val thumbH = h - pad * 2
        val maxShift = (w - pad * 2) - thumbW
        val thumbX = x + pad + (maxShift * prog).roundToInt()
        val thumbCol = PanelTheme.lerpArgb(PanelTheme.PAPER_INPUT, PanelTheme.INK_CONSOLE, prog)
        g.fill(thumbX, y + pad, thumbX + thumbW, y + pad + thumbH, thumbCol)

        hitRegions.add(
            HitRegion(x, y, w, h, widgetId = "tg.$controlId", tooltipKey = tooltipKey, enabled = enabled, onClick = onToggle)
        )
    }

    private fun renderSegmentedSelector(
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

        g.fill(x, y, x + w, y + h, PanelTheme.PAPER_INPUT)
        PanelTheme.drawOutline(g, x, y, w, h, PanelTheme.INK_CONSOLE)

        val targetSlideX = (x + clampedIdx * cellW).toFloat()
        val animSlideX = motion.segmentedSlideX(controlId, targetSlideX).roundToInt()
            .coerceIn(x, x + w - cellW)
        val activeCellW = if (clampedIdx == count - 1) (x + w - animSlideX) else cellW
        g.fill(animSlideX, y, animSlideX + activeCellW, y + h, PanelTheme.INK_CONSOLE)

        for (i in 0 until count) {
            val cx = x + i * cellW
            val cw = if (i == count - 1) (x + w - cx) else cellW
            if (i > 0) {
                g.fill(cx, y + 1, cx + 1, y + h - 1, PanelTheme.LINE_CARD_BORDER)
            }
            val isSel = i == clampedIdx
            val hovered = enabled && mouseX >= cx && mouseX < cx + cw && mouseY >= y && mouseY < y + h
            val hv = motion.widgetHover("seg.$controlId.$i", hovered)
            val txt = ellipsize(labels[i], cw - 6)
            val tx = cx + (cw - this.font.width(txt)) / 2
            val ty = y + (h - 8) / 2
            val fg = if (isSel) {
                PanelTheme.TEXT_ON_DARK
            } else {
                PanelTheme.lerpArgb(PanelTheme.TEXT_INK, PanelTheme.ACCENT_ORANGE, hv * 0.8f)
            }
            g.drawString(this.font, txt, tx, ty, fg, false)

            hitRegions.add(
                HitRegion(cx, y, cw, h, widgetId = "seg.$controlId.$i", tooltipKey = tooltipKey, enabled = enabled) {
                    onSelect(i)
                }
            )
        }
    }

    private fun renderPrecisionSlider(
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

        g.fill(x, y, x + w, y + trackH, PanelTheme.PAPER_SUBPANEL)
        PanelTheme.drawOutline(g, x, y, w, trackH, PanelTheme.LINE_CARD_BORDER)
        val fillW = (w * norm).roundToInt()
        if (fillW > 0) {
            val fillCol = if (activeDragSliderId == sliderId) PanelTheme.ACCENT_ORANGE else PanelTheme.INK_CONSOLE
            g.fill(x, y, x + fillW, y + trackH, fillCol)
        }

        val knobX = (x + fillW - 2).coerceIn(x, x + w - 4)
        g.fill(knobX, y - 3, knobX + 4, y + trackH + 3, PanelTheme.INK_CONSOLE)
        g.drawString(this.font, valueText, x + w + 6, y - 1, PanelTheme.TEXT_INK, false)

        val applyNorm: (Double) -> Unit = { n ->
            val raw = minVal + n * span
            val snapped = if (stepVal > 0.0) {
                (kotlin.math.round((raw - minVal) / stepVal) * stepVal + minVal).coerceIn(minVal, maxVal)
            } else {
                raw.coerceIn(minVal, maxVal)
            }
            onValueChange(snapped)
        }

        sliderRegions.add(DragSliderRegion(sliderId, x, y - 5, w, trackH + 10, enabled, applyNorm))
        if (tooltipKey != null) {
            hitRegions.add(HitRegion(x, y - 5, w + 46, trackH + 10, tooltipKey = tooltipKey, enabled = enabled) {})
        }
    }

    private fun drawInteractiveChamferButton(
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
        val hovered = enabled && mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h
        val hv = motion.widgetHover("btn.$id", hovered)
        val pressY = (motion.widgetPress("btn.$id") * 1f).roundToInt()

        val baseBg = when {
            !enabled -> PanelTheme.PAPER_MUTED_BLOCK
            accentHighlight -> PanelTheme.ACCENT_ORANGE
            dangerStyle -> PanelTheme.PAPER_MUTED_BLOCK
            primary -> PanelTheme.INK_CONSOLE
            else -> PanelTheme.PAPER_SUBPANEL
        }
        val hoverBg = when {
            !enabled -> PanelTheme.PAPER_MUTED_BLOCK
            accentHighlight -> PanelTheme.ACCENT_ORANGE_HOVER
            dangerStyle -> PanelTheme.STATE_DANGER
            primary -> PanelTheme.ACCENT_ORANGE
            else -> PanelTheme.INK_CONSOLE
        }
        val bg = PanelTheme.lerpArgb(baseBg, hoverBg, hv)

        val baseFg = when {
            !enabled -> PanelTheme.TEXT_MUTED
            accentHighlight || primary -> PanelTheme.TEXT_ON_DARK
            dangerStyle -> PanelTheme.STATE_DANGER
            else -> PanelTheme.TEXT_INK
        }
        val hoverFg = if (!enabled) PanelTheme.TEXT_MUTED else PanelTheme.TEXT_ON_DARK
        val fg = PanelTheme.lerpArgb(baseFg, hoverFg, hv)

        val chamfer = min(5, max(3, h / 4))
        PanelTheme.drawChamferedBox(g, x, y + pressY, w, h, chamferBottomRight = chamfer, fillColor = bg)
        val tx = x + max(4, (w - this.font.width(label)) / 2)
        val ty = y + pressY + max(2, (h - 8) / 2)
        g.drawString(this.font, label, tx, ty, fg, false)

        hitRegions.add(
            HitRegion(x, y, w, h, widgetId = "btn.$id", tooltipKey = tooltipKey, enabled = enabled, onClick = onClick)
        )
    }

    // =========================================================================
    // 底部操作条、熔断保护降级卡、浮动提示与本地预览投射
    // =========================================================================

    private fun renderFooterBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        g.fill(x, y, x + w, y + h, PanelTheme.PAPER_FOOTER)
        g.fill(x, y, x + w, y + 1, PanelTheme.LINE_CARD_BORDER)

        val locked = viewModel.isReadOnlyLocked
        val unsaved = viewModel.hasUnsavedDrafts

        val saveLabel = tr("epiphy.config.button.save")
        val cancelLabel = tr("epiphy.config.button.cancel")
        val resetLabel = tr("epiphy.config.button.resetPage")

        val saveW = max(78, this.font.width(saveLabel) + 18)
        val cancelW = max(48, this.font.width(cancelLabel) + 16)
        val resetW = max(56, this.font.width(resetLabel) + 16)
        val btnH = 20
        val btnY = y + (h - btnH) / 2

        val saveX = x + w - saveW - 10
        val cancelX = saveX - cancelW - 6
        val resetX = cancelX - resetW - 6

        drawInteractiveChamferButton(
            g = g,
            id = "footer.reset",
            label = resetLabel,
            x = resetX,
            y = btnY,
            w = resetW,
            h = btnH,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false,
            enabled = !locked
        ) {
            viewModel.resetActiveSectionDrafts()
        }

        drawInteractiveChamferButton(
            g = g,
            id = "footer.cancel",
            label = cancelLabel,
            x = cancelX,
            y = btnY,
            w = cancelW,
            h = btnH,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = false
        ) {
            onClose()
        }

        drawInteractiveChamferButton(
            g = g,
            id = "footer.save",
            label = saveLabel,
            x = saveX,
            y = btnY,
            w = saveW,
            h = btnH,
            mouseX = mouseX,
            mouseY = mouseY,
            primary = true,
            accentHighlight = unsaved,
            enabled = !locked
        ) {
            viewModel.commitAllDrafts()
        }

        val dotCol: Int
        val statusText: String
        when {
            locked -> {
                dotCol = PanelTheme.STATE_DANGER
                statusText = tr("epiphy_surface2d.panel.footer.quarantineReadOnly")
            }
            unsaved -> {
                dotCol = PanelTheme.ACCENT_ORANGE
                statusText = tr("epiphy_surface2d.panel.footer.unsavedChanges")
            }
            else -> {
                dotCol = PanelTheme.STATE_OK
                statusText = tr("epiphy_surface2d.panel.footer.synced")
            }
        }
        val maxStatusW = max(60, resetX - (x + 22))
        g.fill(x + 10, y + (h - 4) / 2, x + 14, y + (h - 4) / 2 + 4, dotCol)
        g.drawString(this.font, ellipsize(statusText, maxStatusW), x + 19, y + (h - 8) / 2, PanelTheme.TEXT_BODY, false)
    }

    private fun renderToastBannerIfActive(g: GuiGraphics, sx: Int, y: Int, sw: Int) {
        val toast = viewModel.activeToast ?: return
        val reveal = motion.currentToastReveal()
        if (reveal <= 0.02f) return
        val msg = tr(toast.messageKey, *toast.args.toTypedArray())
        val boxW = min(sw - 32, max(160, this.font.width(msg) + 28))
        val boxX = sx + (sw - boxW) / 2
        val slideOffset = ((1f - reveal) * 6f).roundToInt()
        val drawY = y + slideOffset

        PanelTheme.drawChamferedBox(
            g = g,
            x = boxX,
            y = drawY,
            w = boxW,
            h = 22,
            chamferBottomRight = 5,
            fillColor = PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, reveal)
        )
        val barCol = if (toast.ok) PanelTheme.ACCENT_ORANGE else PanelTheme.STATE_DANGER
        g.fill(boxX, drawY, boxX + 4, drawY + 22, PanelTheme.withAlpha(barCol, reveal))
        g.drawString(
            this.font,
            ellipsize(msg, boxW - 16),
            boxX + 10,
            drawY + 7,
            PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK, reveal),
            false
        )
    }

    private fun renderHoveredTooltip(g: GuiGraphics, mouseX: Int, mouseY: Int) {
        if (activeDragSliderId != null) return
        val hoveredHit = hitRegions.asReversed().firstOrNull { it.contains(mouseX.toDouble(), mouseY.toDouble()) } ?: return
        val text = when {
            hoveredHit.rawTooltipText != null -> hoveredHit.rawTooltipText
            hoveredHit.tooltipKey != null -> {
                val resolved = tr(hoveredHit.tooltipKey, *hoveredHit.tooltipArgs.toTypedArray())
                if (resolved == hoveredHit.tooltipKey) null else resolved
            }
            else -> null
        } ?: return

        val rawLines = text.split('\n').filter { it.isNotBlank() }
        if (rawLines.isEmpty()) return
        val screenFont = this.font
        val wrapped = ArrayList<net.minecraft.util.FormattedCharSequence>()
        for (ln in rawLines) {
            wrapped.addAll(screenFont.split(net.minecraft.network.chat.Component.literal(ln), 230))
        }
        if (wrapped.isEmpty()) return

        val maxLineW = wrapped.maxOf { screenFont.width(it) }
        val boxW = maxLineW + 14
        val boxH = wrapped.size * 11 + 10
        val tx = (mouseX + 10).coerceIn(6, max(6, this.width - boxW - 6))
        val ty = (mouseY + 12).coerceIn(6, max(6, this.height - boxH - 6))

        g.pose().withPose {
            translate(0.0, 0.0, 300.0)
            g.fill(tx, ty, tx + boxW, ty + boxH, PanelTheme.INK_CONSOLE)
            g.fill(tx, ty, tx + 24, ty + 2, PanelTheme.ACCENT_ORANGE)
            for ((idx, seq) in wrapped.withIndex()) {
                g.drawString(screenFont, seq, tx + 7, ty + 6 + idx * 11, PanelTheme.TEXT_ON_DARK, false)
            }
        }
    }

    private fun renderSubViewGuarded(
        g: GuiGraphics,
        breaker: RenderFaultCircuitBreaker,
        vx: Int,
        vy: Int,
        vw: Int,
        mouseX: Int,
        mouseY: Int,
        block: () -> Int
    ): Int {
        if (breaker.isTripped) {
            val cardW = min(vw - 28, 320)
            val cardX = vx + (vw - cardW) / 2
            val cardY = vy + 24
            PanelTheme.drawEditorialSheet(g, cardX, cardY, cardW, 64, anchorColor = PanelTheme.STATE_DANGER)
            g.drawString(
                this.font,
                ellipsize(tr("epiphy_surface2d.panel.breaker.trippedTitle"), cardW - 20),
                cardX + 10,
                cardY + 12,
                PanelTheme.STATE_DANGER,
                false
            )
            val rstLabel = tr("epiphy_surface2d.panel.breaker.resetBtn")
            val rstW = this.font.width(rstLabel) + 18
            drawInteractiveChamferButton(
                g, "brk.reset", rstLabel, cardX + 10, cardY + 34, rstW, 20, mouseX, mouseY, primary = true, dangerStyle = true
            ) {
                breaker.reset()
            }
            return 100
        }
        var heightOut = 100
        breaker.runGuarded {
            heightOut = block()
        }
        return heightOut
    }

    private fun projectLocalPreviewBanner() {
        val env = Surface2DFrameEnvelope(
            action = SurfaceAction.PUSH,
            namespace = PREVIEW_NAMESPACE,
            slotId = "console_stage_preview",
            group = "preview",
            lifeMode = SurfaceLifeMode.TIMED,
            stayMs = viewModel.sandboxStayMs,
            fadeMs = 360,
            posPreset = "above_hotbar",
            scale = viewModel.sandboxScale.toFloat(),
            angleDeg = viewModel.sandboxAngleDeg.toFloat(),
            title = tr("epiphy_surface2d.panel.debug.previewHeadline"),
            sub = tr("epiphy_surface2d.panel.debug.previewSubline"),
            colorRgb = PanelTheme.rgb24(viewModel.sandboxAccentColorArgb()),
            outlineMode = TextOutlineMode.GLOW,
            shakeMode = viewModel.sandboxShakeMode,
            typewriter = viewModel.sandboxTypewriter
        )
        Surface2DClientEngine.enqueueEnvelope(env)
    }

    // =========================================================================
    // 鼠标、滚轮与键盘事件处理
    // =========================================================================

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button == 0) {
            searchInputFocused = false
            for (sl in sliderRegions.asReversed()) {
                if (sl.enabled && sl.contains(mouseX, mouseY)) {
                    activeDragSliderId = sl.id
                    sl.applyMouseX(mouseX)
                    return true
                }
            }
            val hit = hitRegions.asReversed().firstOrNull { it.contains(mouseX, mouseY) }
            if (hit != null) {
                if (hit.enabled) {
                    if (hit.widgetId != null) {
                        motion.triggerWidgetPress(hit.widgetId)
                    }
                    hit.onClick.invoke()
                }
                return true
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        val dragId = activeDragSliderId
        if (button == 0 && dragId != null) {
            val sl = sliderRegions.firstOrNull { it.id == dragId }
            if (sl != null && sl.enabled) {
                sl.applyMouseX(mouseX)
                return true
            }
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (button == 0 && activeDragSliderId != null) {
            activeDragSliderId = null
            return true
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            val b = cachedTopologyListBounds
            if (b[2] > 0 && mouseX >= b[0] && mouseX < b[0] + b[2] && mouseY >= b[1] && mouseY < b[1] + b[3]) {
                topologyListScrollY = (topologyListScrollY - delta * 22.0).coerceIn(0.0, topologyListMaxScroll)
                return true
            }
        }
        targetScrollY = (targetScrollY - delta * 24.0).coerceIn(0.0, maxScrollY())
        return true
    }

    override fun charTyped(codePoint: Char, modifiers: Int): Boolean {
        if (searchInputFocused && SharedConstants.isAllowedChatCharacter(codePoint)) {
            viewModel.updateEomFilter(viewModel.eomFilterQuery + codePoint)
            return true
        }
        return super.charTyped(codePoint, modifiers)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (searchInputFocused) {
            when (keyCode) {
                GLFW.GLFW_KEY_BACKSPACE -> {
                    val cur = viewModel.eomFilterQuery
                    if (cur.isNotEmpty()) {
                        viewModel.updateEomFilter(cur.dropLast(1))
                    }
                    return true
                }
                GLFW.GLFW_KEY_ESCAPE, GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> {
                    searchInputFocused = false
                    return true
                }
            }
        }
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            onClose()
            return true
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun onClose() {
        Surface2DClientEngine.clearByOwnerNamespace(PREVIEW_NAMESPACE)
        this.minecraft?.setScreen(parent)
    }

    override fun isPauseScreen(): Boolean = false

    private fun ellipsize(text: String, maxWidth: Int): String {
        if (maxWidth <= 8) return ""
        if (this.font.width(text) <= maxWidth) return text
        val dots = ".."
        val targetW = (maxWidth - this.font.width(dots)).coerceAtLeast(4)
        return this.font.plainSubstrByWidth(text, targetW) + dots
    }
}
