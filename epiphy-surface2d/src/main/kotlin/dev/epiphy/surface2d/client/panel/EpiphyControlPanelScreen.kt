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
 * Epiphy 通用模块化 GUI 控制台宿主基座（融合「终末地精密工业层次」与「《星空》NASA 朋克」）。
 *
 * 架构边界与已知边界：
 * 1. **纯基座职责隔离**：本类仅消费 `:epiphy-api` 的 `ControlPanelRegistry` 中由各模块自主注册的抽象贡献器（概览指标、模块状态、
 *    配置分区、纯数据拓扑图节点/边及诊断健康行），**不直接耦合任何上游或兄弟模块的内部探针、EOM 织入器或 Mixin 类**；
 * 2. **精密裁剪与抗锯齿材质**：嵌套视口统一经 [ScissorStack.pushRect]（基于精确 `(x, y, width, height)` 矩形交集）配对保护；
 *    全部斜切几何块、卡片高光切面、状态圆点、天体测绘仪背景环与拓扑箭头委托 [SmoothVectorRenderer] 做屏幕亚像素羽化抗锯齿绘制；
 * 3. **已知边界**：`render()` 每帧会推进界面动效插值、刷新羽化缓存、采样帧耗时并重建当前帧命中/滚动区域状态，但对业务配置、持久化草稿及 EOM 治理状态保持只读；关闭界面或再次按下绑定呼出键（默认小键盘 `Num Lock`）时自动清理本地预览图层并还原父界面。
 */
class EpiphyControlPanelScreen @JvmOverloads constructor(
    private val parent: Screen?,
    private val initialFocusSectionId: String? = null,
    private val initialTab: PanelWorkspaceTab? = null
) : Screen(BusMessages.ui("epiphy_surface2d.panel.title")) {

    companion object {
        const val PREVIEW_NAMESPACE: String = "epiphy_panel_preview"

        // 会话级概览模块显隐记忆（重开控制台保持用户上次在圆盘中开关的布局组合）
        internal var ovShowMetrics: Boolean = true
        internal var ovShowPerf: Boolean = true
        internal var ovShowSession: Boolean = true
        internal var ovShowEnv: Boolean = true
        internal var ovShowHealth: Boolean = false
        internal var ovShowDomains: Boolean = false

        /**
         * 计算多深度分层视差的单层 2D 偏移 `[dx, dy]`（无矩阵斜切，消除轴对齐卡片边缘的 1°~2° 阶梯锯齿，
         * 通过远景负深度与近景正深度差产生真实前后景深层次）。
         */
        @JvmStatic
        fun computeOverviewLayerOffset(px: Float, py: Float, weight: Float, depth: Float, outXY: FloatArray) {
            val w = weight.coerceIn(0f, 1f)
            val cpx = px.coerceIn(-1f, 1f)
            val cpy = py.coerceIn(-1f, 1f)
            outXY[0] = cpx * depth * 6.8f * w
            outXY[1] = cpy * depth * 4.8f * w
        }

        /**
         * 计算环形扇区沿圆弧切线方向的文字旋转角（度），并自动翻转下半圈文字以确保始终正向可读、不倒立。
         */
        @JvmStatic
        fun computeSectorLabelAngleDeg(centerDeg: Double): Float {
            var rot = (centerDeg + 90.0) % 360.0
            if (rot > 180.0) rot -= 360.0
            if (rot <= -180.0) rot += 360.0
            if (rot > 90.0) rot -= 180.0
            if (rot < -90.0) rot += 180.0
            return rot.toFloat()
        }

        /**
         * 极坐标环形扇区命中测试：命中返回 `0 until sectorCount` 的扇区索引，未命中返回 `-1`。
         */
        @JvmStatic
        fun hitTestAnnularSector(
            mx: Double,
            my: Double,
            cx: Float,
            cy: Float,
            innerR: Float,
            outerR: Float,
            sectorCount: Int,
            startCenterDeg: Double = -90.0,
            gapDeg: Double = 4.0
        ): Int {
            if (sectorCount <= 0 || outerR <= innerR) return -1
            val dx = mx - cx
            val dy = my - cy
            val dist = kotlin.math.hypot(dx, dy)
            if (dist < innerR - 1.5 || dist > outerR + 3.0) return -1
            val angDeg = Math.toDegrees(kotlin.math.atan2(dy, dx))
            val stepDeg = 360.0 / sectorCount
            val halfSpan = (stepDeg - gapDeg) * 0.5
            for (i in 0 until sectorCount) {
                val center = startCenterDeg + i * stepDeg
                var diff = (angDeg - center) % 360.0
                if (diff > 180.0) diff -= 360.0
                if (diff < -180.0) diff += 360.0
                if (kotlin.math.abs(diff) <= halfSpan) {
                    return i
                }
            }
            return -1
        }
    }

    internal class HitRegion(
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

    internal class DragSliderRegion(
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

    internal val panelFont: net.minecraft.client.gui.Font get() = this.font
    internal val panelWidth: Int get() = this.width
    internal val panelHeight: Int get() = this.height
    internal val panelMinecraft: Minecraft? get() = this.minecraft

    internal val viewModel = ControlPanelViewModel()
    internal val motion = PanelMotionController()
    internal val scissorStack = ScissorStack()
    internal val graphCamera = GraphCamera2D()

    internal val overviewBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Overview", 3)
    internal val controlsBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Controls", 3)
    internal val topologyBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Topology", 3)
    internal val debugBreaker = RenderFaultCircuitBreaker("EpiphySurface2D", "Panel.Telemetry", 3)

    private val hitRegions = ArrayList<HitRegion>(128)
    private val sliderRegions = ArrayList<DragSliderRegion>(12)
    internal val clipScratch = IntArray(4)
    internal val wipeSpanScratch = FloatArray(2)
    internal var activeDragSliderId: String? = null
    private var draggingGraphCanvas: Boolean = false
    private var pendingDragNode: TopologyGraphRenderer.GraphClickTarget? = null
    internal var draggingNodeId: String? = null
    private var nodeDragStartX: Double = 0.0
    private var nodeDragStartY: Double = 0.0
    private var nodeDragMoved: Boolean = false
    internal val cachedGraphTargets = ArrayList<TopologyGraphRenderer.GraphClickTarget>(32)
    internal var cachedGraphCanvasBounds: IntArray = intArrayOf(0, 0, 0, 0)
    internal var activeGraphSupportsCamera: Boolean = false
    internal var lastClickedNodeId: String? = null
    internal var lastClickedNodeMs: Long = 0L
    internal var lastClickedDrawerTargetId: String? = null
    internal var lastClickedDrawerMs: Long = 0L
    internal var searchInputFocused: Boolean = false
    internal var searchSelectionAll: Boolean = false
    internal var topologyDrawerExpanded: Boolean = true
    internal var inspectorDetailExpanded: Boolean = false
    internal var inspectorPinnedOpen: Boolean = false
    internal var targetInspectorHeightPx: Double = 50.0
    internal var inspectorScrollY: Double = 0.0
    internal var inspectorMaxScrollY: Double = 0.0
    internal val cachedInspectorScrollBounds: IntArray = intArrayOf(0, 0, 0, 0)
    internal var lastInspectorSignature: String = ""
    private var hoveredTooltipKeyId: String = ""
    private var hoveredTooltipStartMs: Long = 0L

    internal var targetScrollY: Double = 0.0
    private var measuredContentHeight: Int = 0
    internal var topologyListScrollY: Double = 0.0
    internal var topologyListMaxScroll: Double = 0.0
    internal var cachedTopologyListBounds: IntArray = intArrayOf(0, 0, 0, 0)

    private var activeTabTargetX: Double = 0.0
    private var activeTabTargetW: Double = 72.0
    internal var currentShellAlpha: Float = 1f
    private var initializedOnce: Boolean = false

    private val mainScrollbar = PanelIndustrialWidgets.PanelScrollbar()
    internal var overviewTimeWindowSec: Int = 15
    internal val overviewPerfTimesScratch = FloatArray(360)
    internal val overviewPerfNormXScratch = FloatArray(360)
    private var studioDockExpanded: Boolean = false
    internal var overviewParallaxX: Float = 0f
    internal var overviewParallaxY: Float = 0f
    internal var overviewViewportBounds = intArrayOf(0, 0, 0, 0)
    internal var overviewTiltWeight: Float = 0f
    internal val overviewPolarHandlers = ArrayList<(Double, Double) -> Boolean>(4)
    internal var activeControlDropdown: PanelIndustrialWidgets.PanelDropdownOverlay? = null

    internal fun registerHitRegion(region: HitRegion) {
        if (!scissorStack.clipRectToActive(region.x, region.y, region.w, region.h, clipScratch)) {
            return
        }
        hitRegions.add(
            HitRegion(
                x = clipScratch[0],
                y = clipScratch[1],
                w = clipScratch[2],
                h = clipScratch[3],
                widgetId = region.widgetId,
                tooltipKey = region.tooltipKey,
                tooltipArgs = region.tooltipArgs,
                rawTooltipText = region.rawTooltipText,
                enabled = region.enabled,
                onClick = region.onClick
            )
        )
    }

    internal fun registerSliderRegion(slider: DragSliderRegion) {
        if (!scissorStack.clipRectToActive(slider.x, slider.y, slider.w, slider.h, clipScratch)) {
            return
        }
        // 保持滑块横向归一化轨道映射使用原始 (slider.x, slider.w)，仅将垂直命中范围裁剪至当前可见视口
        val visY = clipScratch[1]
        val visH = clipScratch[3]
        sliderRegions.add(
            DragSliderRegion(
                id = slider.id,
                x = slider.x,
                y = visY,
                w = slider.w,
                h = visH,
                enabled = slider.enabled,
                onNormalizedChange = slider.onNormalizedChange
            )
        )
    }

    override fun init() {
        super.init()
        if (!initializedOnce) {
            initializedOnce = true
            viewModel.initializeSession(initialFocusSectionId, initialTab)
            motion.triggerScreenEntrance()
            motion.triggerTabTransition(direction = 1, snapScrollZero = true)
        }
    }

    override fun resize(minecraft: Minecraft, width: Int, height: Int) {
        super.resize(minecraft, width, height)
        graphCamera.pendingInitialFit = true
    }

    private fun shellWidth(): Int = (this.width - 20).coerceIn(340, 720)
    private fun shellHeight(): Int = (this.height - 16).coerceIn(228, 448)
    private fun shellX(): Int = max(10, (this.width - shellWidth()) / 2)
    private fun shellY(): Int = max(8, (this.height - shellHeight()) / 2)

    internal fun viewportHeight(): Int =
        max(90, shellHeight() - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.RIBBON_HEIGHT - PanelTheme.FOOTER_HEIGHT - 2)

    private fun maxScrollY(): Double = max(0, measuredContentHeight - viewportHeight() + 14).toDouble()

    internal fun clampScroll() {
        targetScrollY = targetScrollY.coerceIn(0.0, maxScrollY())
        topologyListScrollY = topologyListScrollY.coerceIn(0.0, topologyListMaxScroll)
    }

    internal fun switchWorkspace(tab: PanelWorkspaceTab, focusKey: String? = null) {
        activeControlDropdown = null
        val prevOrd = viewModel.activeTab.ordinal
        val nextOrd = tab.ordinal
        if (viewModel.activeTab != tab) {
            viewModel.switchTab(tab)
            searchInputFocused = false
            targetScrollY = 0.0
            motion.triggerTabTransition(direction = if (nextOrd >= prevOrd) 1 else -1, snapScrollZero = true)
        }
        if (focusKey != null) {
            motion.triggerGuidedFocus(focusKey)
        }
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        OverviewRuntimeSampler.recordFrameSample(System.nanoTime())
        SmoothVectorRenderer.refreshFrameFeatherCache()
        viewModel.expireToastIfElapsed()
        hitRegions.clear()
        sliderRegions.clear()
        overviewPolarHandlers.clear()
        cachedTopologyListBounds[0] = 0
        cachedTopologyListBounds[1] = 0
        cachedTopologyListBounds[2] = 0
        cachedTopologyListBounds[3] = 0
        cachedGraphCanvasBounds[0] = 0
        cachedGraphCanvasBounds[1] = 0
        cachedGraphCanvasBounds[2] = 0
        cachedGraphCanvasBounds[3] = 0
        cachedInspectorScrollBounds[0] = 0
        cachedInspectorScrollBounds[1] = 0
        cachedInspectorScrollBounds[2] = 0
        cachedInspectorScrollBounds[3] = 0
        activeGraphSupportsCamera = false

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
            inspectorVisible = viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY &&
                viewModel.topologyViewMode != PanelTopologyViewMode.LIST_LEDGER,
            topoDrawerExpanded = topologyDrawerExpanded,
            targetInspectorHeight = targetInspectorHeightPx
        )
        graphCamera.step(motion.lastFrameDtSeconds)

        if (motion.isExitFinished()) {
            finishCloseNow()
            return
        }

        val openProgress = motion.currentScreenOpen()
        val isOverview = viewModel.activeTab == PanelWorkspaceTab.OVERVIEW_GUIDE
        val targetPx = if (isOverview && sw > 0) ((mouseX - (sx + sw * 0.5f)) / (sw * 0.5f)).coerceIn(-1f, 1f) else 0f
        val targetPy = if (isOverview && sh > 0) ((mouseY - (syBase + sh * 0.5f)) / (sh * 0.5f)).coerceIn(-1f, 1f) else 0f
        val smoothK = min(1f, motion.lastFrameDtSeconds * 6f)
        overviewParallaxX += (targetPx - overviewParallaxX) * smoothK
        overviewParallaxY += (targetPy - overviewParallaxY) * smoothK

        val enterOffsetY = ((1f - openProgress) * 6f).roundToInt()
        val sy = syBase + enterOffsetY
        val vx = sx + 2
        val vy = sy + PanelTheme.TOP_BAR_HEIGHT + PanelTheme.RIBBON_HEIGHT
        val vw = max(160, sw - 4)
        val vh = max(90, sh - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.RIBBON_HEIGHT - PanelTheme.FOOTER_HEIGHT - 2)

        // 1. 全屏背景遮罩（仅做遮罩渐变；主壳体改用自检扫描裁剪开合，避免全局透明度重影及头像透底）
        guiGraphics.fill(0, 0, this.width, this.height, PanelTheme.withAlpha(PanelTheme.BG_SCREEN_SCRIM, openProgress))

        currentShellAlpha = 1f
        val revealH = PanelIndustrialWidgets.IndustrialBootTransition.computeScissorHeight(sh + 24, openProgress)
        if (revealH <= 2) {
            return
        }

        scissorStack.pushRect(guiGraphics, sx - 16, sy - 14, sw + 240, revealH)
        try {
            guiGraphics.pose().withPose {
                guiGraphics.fill(sx + 1, sy + 1, sx + sw - 1, sy + sh - 1, PanelTheme.PAPER_CANVAS)
                PanelTheme.drawIndustrialShellFrame(guiGraphics, sx, sy, sw, sh)

                // 2. 顶部深钨钢 CONSOLE 导航栏（含等距遥测脉冲刻度）+ 群星四色扫掠细横带
                renderTopConsoleBar(guiGraphics, sx, sy, sw, mouseX, mouseY)
                PanelTheme.drawConstellationRibbon(
                    guiGraphics,
                    sx + 2,
                    sy + PanelTheme.TOP_BAR_HEIGHT,
                    sw - 4,
                    PanelTheme.RIBBON_HEIGHT,
                    motion.ageSeconds
                )

                // 3. 主工作区视口（精确轴对齐 pushRect 裁剪 + 仅概览页单标量等高线与零 Z 越界 2D 伪 3D 视差）
                overviewViewportBounds[0] = vx
                overviewViewportBounds[1] = vy
                overviewViewportBounds[2] = vw
                overviewViewportBounds[3] = vh
                scissorStack.pushRect(guiGraphics, vx, vy, vw, vh)
                try {
                    if (isOverview) {
                        PanelTheme.drawOverviewControlCenterBackdrop(
                            guiGraphics,
                            this@EpiphyControlPanelScreen.font,
                            vx,
                            vy,
                            vw,
                            vh,
                            motion.ageSeconds,
                            overviewParallaxX,
                            overviewParallaxY
                        )
                    } else {
                        PanelTheme.drawOrbitalBackdrop(guiGraphics, this@EpiphyControlPanelScreen.font, vx, vy, vw, vh, motion.ageSeconds)
                    }

                    val scrollInt = motion.currentScrollY().roundToInt()
                    val slideX = motion.currentPageSlideX().roundToInt()
                    val contentStartX = vx + PanelTheme.OUTER_PAD + slideX
                    val contentStartY = vy + 11 - scrollInt
                    val contentW = max(120, vw - PanelTheme.OUTER_PAD * 2)

                    measuredContentHeight = when (viewModel.activeTab) {
                        PanelWorkspaceTab.OVERVIEW_GUIDE -> renderSubViewGuarded(
                            guiGraphics, overviewBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            val tiltW = if (!motion.isClosing && openProgress > 0.35f) {
                                ((openProgress - 0.35f) / 0.65f).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            overviewTiltWeight = tiltW
                            renderOverviewPage(guiGraphics, contentStartX, contentStartY, contentW, vh, mouseX, mouseY, openProgress)
                        }

                        PanelWorkspaceTab.MODULE_CONTROLS -> renderSubViewGuarded(
                            guiGraphics, controlsBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            renderModuleSettingsPage(guiGraphics, contentStartX, contentStartY, contentW, mouseX, mouseY)
                        }

                        PanelWorkspaceTab.EOM_TOPOLOGY -> renderSubViewGuarded(
                            guiGraphics, topologyBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            renderTopologyPage(guiGraphics, vx + 10 + slideX, vy + 8, vw - 20, vh - 14, mouseX, mouseY)
                        }

                        PanelWorkspaceTab.DEBUG_WORKBENCH -> renderSubViewGuarded(
                            guiGraphics, debugBreaker, vx, vy, vw, mouseX, mouseY
                        ) {
                            renderTelemetryAndStagePage(guiGraphics, contentStartX, contentStartY, contentW, mouseX, mouseY)
                        }
                    }

                    val maxScr = maxScrollY()
                    if (maxScr > 2.0 && viewModel.activeTab != PanelWorkspaceTab.EOM_TOPOLOGY) {
                        mainScrollbar.render(
                            g = guiGraphics,
                            x = vx + vw - 7,
                            y = vy + 4,
                            trackH = vh - 8,
                            viewportH = vh,
                            contentH = max(vh, measuredContentHeight + 14),
                            scrollY = motion.currentScrollY(),
                            mouseX = mouseX,
                            mouseY = mouseY
                        )
                    }
                } finally {
                    guiGraphics.flush()
                    scissorStack.pop(guiGraphics)
                }

                // 4. 底部操作状态栏 + 浮动操作反馈横幅 + 右侧外挂可收起 Studio 创作台底座
                renderFooterBar(guiGraphics, sx + 2, sy + sh - PanelTheme.FOOTER_HEIGHT - 2, sw - 4, PanelTheme.FOOTER_HEIGHT, mouseX, mouseY)
                renderToastBannerIfActive(guiGraphics, sx, sy + sh - PanelTheme.FOOTER_HEIGHT - 28, sw)
                renderRightStudioDock(guiGraphics, sx, sy, sw, sh, mouseX, mouseY)
                PanelIndustrialWidgets.IndustrialBootTransition.drawScanLeadingEdge(guiGraphics, sx, sy, sw, revealH, openProgress)
                guiGraphics.flush()
            }
        } finally {
            scissorStack.pop(guiGraphics)
            RenderSystem.setShaderColor(1f, 1f, 1f, 1f)
        }

        val dd = activeControlDropdown
        if (dd != null) {
            dd.render(guiGraphics, this.font, motion, scissorStack, this.width, this.height, mouseX, mouseY)
        } else if (!motion.isClosing && openProgress > 0.85f) {
            renderHoveredTooltip(guiGraphics, mouseX, mouseY)
        }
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
        val barX = sx + 2
        val barY = sy + 2
        val barW = sw - 4
        val barH = PanelTheme.TOP_BAR_HEIGHT - 2
        g.fill(barX, barY, barX + barW, barY + barH, PanelTheme.INK_CONSOLE)

        // 左侧亚像素抗锯齿斜切宇航橙徽标 + CONSOLE 铭文
        val logoX = barX + 10
        val logoY = barY + (barH - 20) / 2
        PanelTheme.drawChamferedBox(
            g = g,
            x = logoX,
            y = logoY,
            w = 20,
            h = 20,
            chamferBottomRight = 5,
            fillColor = PanelTheme.ACCENT_ORANGE,
            chamferTopLeft = 2
        )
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

        // 平滑横移的抗锯齿宇航橙右下 45° 斜切选中块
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
                    g.fill(slot.x + 7, barY + barH - 2, slot.x + 7 + underlineW, barY + barH, PanelTheme.ACCENT_ORANGE)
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
                g.drawString(screenFont, slot.label, slot.x + 10, barY + 5, mainColor, false)
                val subCol = if (isSel) {
                    PanelTheme.withAlpha(PanelTheme.INK_CONSOLE, 0.80f)
                } else {
                    PanelTheme.lerpArgb(PanelTheme.withAlpha(PanelTheme.TEXT_ON_DARK_DIM, 0.72f), PanelTheme.ACCENT_ORANGE, hv * 0.65f)
                }
                g.pose().withPose {
                    translate((slot.x + 10).toDouble(), (barY + 18).toDouble(), 0.0)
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
                    widgetId = "top.tab.${slot.tab.name}"
                ) {
                    switchWorkspace(slot.tab)
                }
            )
        }

        // 右侧：抗锯齿斜切关闭按钮 + 运行模式胶囊 + 中间过渡区工业脉冲细竖刻度
        val closeLabel = tr("epiphy_surface2d.panel.closeBtn")
        val closeW = screenFont.width(closeLabel) + 16
        val closeH = 20
        val closeX = barX + barW - closeW - 8
        val closeY = barY + (barH - closeH) / 2
        val closeHovered = mouseX >= closeX && mouseX < closeX + closeW && mouseY >= closeY && mouseY < closeY + closeH
        val closeHv = motion.widgetHover("top.close", closeHovered)
        val closePress = (motion.widgetPress("top.close") * 1f).roundToInt()
        val closeBg = PanelTheme.lerpArgb(PanelTheme.PAPER_CARD, PanelTheme.ACCENT_ORANGE, closeHv * 0.85f)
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
        val pillW = screenFont.width(modeText) + 22
        val pillX: Int = closeX - pillW - 8
        if (pillX > cursorX + 6) {
            val pillY = barY + (barH - 18) / 2
            PanelTheme.drawChamferedBox(g, pillX, pillY, pillW, 18, chamferBottomRight = 4, fillColor = PanelTheme.INK_CONSOLE_HOVER)
            PanelTheme.drawStatusDot(g, (pillX + 8).toFloat(), (pillY + 9).toFloat(), radius = 2.4f, color = PanelTheme.modeIndicatorColor(mode))
            g.drawString(screenFont, modeText, pillX + 14, pillY + 5, PanelTheme.TEXT_ON_DARK_DIM, false)
            hitRegions.add(HitRegion(pillX, pillY, pillW, 18, tooltipKey = modeTooltipKey) {})

            // 在页签与模式胶囊之间绘制低调克制的工业遥测脉冲竖刻度
            val freeGapW = (pillX - 8) - (cursorX + 6)
            if (freeGapW >= 66) {
                PanelTheme.drawConsoleTelemetryTicks(g, cursorX + 6, barY, freeGapW, barH, motion.ageSeconds)
            }
        }
    }

    // =========================================================================
    // 页签 1：概览（纯基座：动态读取各模块注册的概览读数、健康行与域状态）
    // =========================================================================

    private fun renderRightStudioDock(
        g: GuiGraphics,
        sx: Int,
        sy: Int,
        sw: Int,
        sh: Int,
        mouseX: Int,
        mouseY: Int
    ) {
        val screenFont = this.font
        val dockAnim = motion.toggleProgress("studio.dock", studioDockExpanded)
        val handleW = 16
        val handleH = 74
        val handleY = sy + PanelTheme.TOP_BAR_HEIGHT + 16
        val canHangOutside = (sx + sw + handleW + 2) <= this.width
        val handleX = if (canHangOutside) (sx + sw) else (sx + sw - handleW)

        val fullDrawerW = 166
        val drawerW = (fullDrawerW * dockAnim).roundToInt()
        val targets = ControlPanelRegistry.snapshotStudioTargetsSorted()
        val visibleTargets = targets.take(6)
        val drawerH = (56 + visibleTargets.size * 19).coerceAtMost(max(92, sh - PanelTheme.TOP_BAR_HEIGHT - PanelTheme.FOOTER_HEIGHT - 24))
        val hangDrawerOutside = (sx + sw + handleW + fullDrawerW + 6) <= this.width
        val drawerX = if (hangDrawerOutside) {
            sx + sw + handleW
        } else {
            sx + sw - drawerW - (if (canHangOutside) 0 else handleW)
        }

        g.pose().withPose {
            translate(0.0, 0.0, 220.0)

            val handleHover = mouseX in handleX until (handleX + handleW) && mouseY in handleY until (handleY + handleH)
            val handleBg = if (studioDockExpanded || handleHover) PanelTheme.INK_CONSOLE_HOVER else PanelTheme.INK_CONSOLE
            PanelTheme.drawChamferedBox(
                g = g,
                x = handleX,
                y = handleY,
                w = handleW,
                h = handleH,
                chamferBottomRight = 4,
                fillColor = handleBg,
                outlineColor = if (studioDockExpanded) PanelTheme.ACCENT_ORANGE else PanelTheme.LINE_SHELL_OUTER
            )
            g.fill(handleX + 2, handleY + 4, handleX + handleW - 2, handleY + 6, PanelTheme.ACCENT_ORANGE)
            val tagLetters = arrayOf("S", "T", "D", if (studioDockExpanded) "<" else ">")
            for (idx in tagLetters.indices) {
                g.drawCenteredString(screenFont, tagLetters[idx], handleX + handleW / 2, handleY + 13 + idx * 14, PanelTheme.TEXT_ON_DARK)
            }
            registerHitRegion(
                HitRegion(
                    x = handleX,
                    y = handleY,
                    w = handleW,
                    h = handleH,
                    widgetId = "studio.dockToggle",
                    tooltipKey = "epiphy_surface2d.panel.overview.openStudioTip"
                ) {
                    studioDockExpanded = !studioDockExpanded
                }
            )

            if (drawerW >= 24 && dockAnim > 0.05f) {
                scissorStack.pushRect(g, drawerX, handleY, drawerW, drawerH)
                try {
                    PanelTheme.drawChamferedBox(
                        g = g,
                        x = drawerX,
                        y = handleY,
                        w = drawerW,
                        h = drawerH,
                        chamferBottomRight = 6,
                        fillColor = PanelTheme.PAPER_CARD,
                        outlineColor = PanelTheme.INK_CONSOLE
                    )
                    g.fill(drawerX, handleY, drawerX + min(42, drawerW), handleY + 3, PanelTheme.ACCENT_ORANGE)
                    g.drawString(screenFont, "EPIPHY STUDIO", drawerX + 8, handleY + 8, PanelTheme.TEXT_INK, false)

                    val mainBtnW = drawerW - 16
                    if (mainBtnW >= 40) {
                        drawInteractiveChamferButton(
                            g = g,
                            id = "dock.openStudio",
                            label = ellipsize(tr("epiphy_surface2d.panel.overview.openStudioBtn"), mainBtnW - 6),
                            x = drawerX + 8,
                            y = handleY + 22,
                            w = mainBtnW,
                            h = 19,
                            mouseX = mouseX,
                            mouseY = mouseY,
                            primary = true,
                            accentHighlight = true
                        ) {
                            val studio = EpiphyPanelHostBridge.createStudioScreenOrNull(this@EpiphyControlPanelScreen, null)
                            if (studio != null) {
                                this@EpiphyControlPanelScreen.minecraft?.setScreen(studio)
                            }
                        }

                        var ty = handleY + 46
                        for (tgt in visibleTargets) {
                            val btnH = 17
                            val lbl = ellipsize(tgt.targetId, mainBtnW - 8)
                            drawInteractiveChamferButton(
                                g = g,
                                id = "dock.tgt.${tgt.targetId}",
                                label = lbl,
                                x = drawerX + 8,
                                y = ty,
                                w = mainBtnW,
                                h = btnH,
                                mouseX = mouseX,
                                mouseY = mouseY,
                                primary = false
                            ) {
                                val studio = EpiphyPanelHostBridge.createStudioScreenOrNull(this@EpiphyControlPanelScreen, tgt.targetId)
                                if (studio != null) {
                                    this@EpiphyControlPanelScreen.minecraft?.setScreen(studio)
                                }
                            }
                            ty += btnH + 2
                        }
                    }
                } finally {
                    g.flush()
                    scissorStack.pop(g)
                }
            }
            g.flush()
        }
    }

    // =========================================================================
    // 页签 2：组件设置（动态渲染各模块注册的 PanelSectionContributor）
    // =========================================================================

    private fun renderFooterBar(g: GuiGraphics, x: Int, y: Int, w: Int, h: Int, mouseX: Int, mouseY: Int) {
        g.fill(x, y, x + w, y + h, PanelTheme.PAPER_FOOTER)
        g.fill(x, y, x + w, y + 1, PanelTheme.LINE_CARD_BORDER)

        val locked = viewModel.isReadOnlyLocked
        val unsaved = viewModel.hasUnsavedDrafts

        val saveLabel = tr("epiphy_surface2d.panel.footer.saveBtn")
        val cancelLabel = tr("epiphy_surface2d.panel.footer.cancelBtn")
        val resetLabel = tr("epiphy_surface2d.panel.footer.resetBtn")

        val saveW = max(78, this.font.width(saveLabel) + 18)
        val cancelW = max(48, this.font.width(cancelLabel) + 16)
        val resetW = max(56, this.font.width(resetLabel) + 16)
        val btnH = 20
        val btnY = y + (h - btnH) / 2

        val onControlsTab = viewModel.activeTab == PanelWorkspaceTab.MODULE_CONTROLS
        val saveX = x + w - saveW - 10
        val cancelX = saveX - cancelW - 6
        val resetX = cancelX - resetW - 6

        if (onControlsTab) {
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
            viewModel.failedSaveSectionIds.isNotEmpty() -> {
                dotCol = PanelTheme.STATE_DANGER
                statusText = tr(
                    "epiphy_surface2d.panel.footer.partialSavePending",
                    viewModel.lastSavedSectionCount,
                    viewModel.activeSections.size,
                    viewModel.failedSaveSectionIds.joinToString(", ")
                )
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
        val statusRightEdge = if (onControlsTab) resetX else cancelX
        val maxStatusW = max(60, statusRightEdge - (x + 22))
        PanelTheme.drawStatusDot(g, (x + 12).toFloat(), (y + h * 0.5f), radius = 2.4f, color = dotCol)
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
        if (activeDragSliderId != null) {
            hoveredTooltipKeyId = ""
            return
        }
        val hoveredHit = hitRegions.asReversed().firstOrNull { it.contains(mouseX.toDouble(), mouseY.toDouble()) }
        val text = when {
            hoveredHit == null -> null
            hoveredHit.rawTooltipText != null -> hoveredHit.rawTooltipText
            hoveredHit.tooltipKey != null -> {
                val resolved = tr(hoveredHit.tooltipKey, *hoveredHit.tooltipArgs.toTypedArray())
                if (resolved == hoveredHit.tooltipKey) null else resolved
            }
            else -> null
        }
        if (text.isNullOrBlank()) {
            hoveredTooltipKeyId = ""
            return
        }

        val sig = "${hoveredHit!!.x}:${hoveredHit.y}:${text.hashCode()}"
        val nowMs = System.currentTimeMillis()
        if (sig != hoveredTooltipKeyId) {
            hoveredTooltipKeyId = sig
            hoveredTooltipStartMs = nowMs
            return
        }
        val elapsedMs = nowMs - hoveredTooltipStartMs
        if (elapsedMs < 320L) return
        val fadeAlpha = ((elapsedMs - 320L) / 130f).coerceIn(0.05f, 1f)
        val topBarBottom = shellY() + PanelTheme.TOP_BAR_HEIGHT + PanelTheme.RIBBON_HEIGHT + 3
        PanelIndustrialWidgets.drawIndustrialTooltip(
            g = g,
            font = this.font,
            screenW = this.width,
            screenH = this.height,
            topBoundaryY = topBarBottom,
            mouseX = mouseX,
            mouseY = mouseY,
            text = text,
            fadeAlpha = fadeAlpha
        )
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
        val savedDepth = scissorStack.currentDepth()
        breaker.runGuarded {
            heightOut = block()
        }
        while (scissorStack.currentDepth() > savedDepth) {
            scissorStack.pop(g)
        }
        return heightOut
    }

    internal fun projectLocalPreviewBanner() {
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
    // 鼠标、滚轮与键盘事件处理（支持小键盘 Num 呼出键再次按下收起面板）
    // =========================================================================

    override fun mouseClicked(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (motion.isClosing) return true
        val dd = activeControlDropdown
        if (dd != null) {
            return dd.mouseClicked(mouseX, mouseY, button)
        }
        // 右键点击交互拓扑画布中的任意节点：临时隐藏该节点及杂乱连线以辅助聚焦分析
        if (button == 1 && viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY && activeGraphSupportsCamera) {
            val hitNode = cachedGraphTargets.asReversed().firstOrNull {
                mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
            }
            if (hitNode != null) {
                graphCamera.hideNode(hitNode.nodeId)
                return true
            }
        }
        if (button == 0) {
            searchInputFocused = false
            searchSelectionAll = false
            draggingGraphCanvas = false
            pendingDragNode = null
            draggingNodeId = null
            nodeDragMoved = false
            for (sl in sliderRegions.asReversed()) {
                if (sl.enabled && sl.contains(mouseX, mouseY)) {
                    activeDragSliderId = sl.id
                    sl.applyMouseX(mouseX)
                    return true
                }
            }
            if (mainScrollbar.mouseClicked(mouseX, mouseY, targetScrollY) { next ->
                    targetScrollY = next.coerceIn(0.0, maxScrollY())
                    clampScroll()
                }
            ) {
                return true
            }
            // 在交互拓扑画布内左键点中节点时，先记录待拖拽态（拖动 >4px 移动该节点，原地释放则执行选中/双击）
            if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY && activeGraphSupportsCamera) {
                val cb = cachedGraphCanvasBounds
                if (cb[2] > 0 && mouseX >= cb[0] && mouseX < cb[0] + cb[2] && mouseY >= cb[1] && mouseY < cb[1] + cb[3]) {
                    val hitNode = cachedGraphTargets.asReversed().firstOrNull {
                        mouseX >= it.x && mouseX < it.x + it.w && mouseY >= it.y && mouseY < it.y + it.h
                    }
                    if (hitNode != null) {
                        pendingDragNode = hitNode
                        nodeDragStartX = mouseX
                        nodeDragStartY = mouseY
                        nodeDragMoved = false
                        return true
                    }
                }
            }
            // 概览页视口内优先命中环形扇区与圆盘，再匹配常规矩形热区
            val vb = overviewViewportBounds
            val inOvViewport = viewModel.activeTab == PanelWorkspaceTab.OVERVIEW_GUIDE &&
                mouseX >= vb[0] && mouseX < vb[0] + vb[2] &&
                mouseY >= vb[1] && mouseY < vb[1] + vb[3]
            val testMx = mouseX
            val testMy = mouseY
            if (inOvViewport) {
                for (handler in overviewPolarHandlers.asReversed()) {
                    if (handler(testMx, testMy)) {
                        return true
                    }
                }
            }
            val hit = hitRegions.asReversed().firstOrNull {
                if (inOvViewport && it.y >= vb[1] && it.y + it.h <= vb[1] + vb[3]) {
                    it.contains(testMx, testMy)
                } else {
                    it.contains(mouseX, mouseY)
                }
            }
            if (hit != null) {
                if (hit.enabled) {
                    if (hit.widgetId != null) {
                        motion.triggerWidgetPress(hit.widgetId)
                    }
                    hit.onClick.invoke()
                } else if (viewModel.isReadOnlyLocked) {
                    viewModel.postToast(false, "epiphy_surface2d.panel.toast.quarantineLocked")
                }
                return true
            }
            if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY && activeGraphSupportsCamera) {
                val cb = cachedGraphCanvasBounds
                if (cb[2] > 0 && mouseX >= cb[0] && mouseX < cb[0] + cb[2] && mouseY >= cb[1] && mouseY < cb[1] + cb[3]) {
                    draggingGraphCanvas = true
                    return true
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button)
    }

    override fun mouseDragged(mouseX: Double, mouseY: Double, button: Int, dragX: Double, dragY: Double): Boolean {
        val dd = activeControlDropdown
        if (dd != null && button == 0) {
            return dd.mouseDragged(mouseY)
        }
        if (button == 0 && mainScrollbar.dragging) {
            mainScrollbar.mouseDragged(mouseY) { next ->
                targetScrollY = next.coerceIn(0.0, maxScrollY())
                clampScroll()
            }
            return true
        }
        val dragId = activeDragSliderId
        if (button == 0 && dragId != null) {
            val sl = sliderRegions.firstOrNull { it.id == dragId }
            if (sl != null && sl.enabled) {
                sl.applyMouseX(mouseX)
                return true
            }
        }
        val pend = pendingDragNode
        if (button == 0 && pend != null && activeGraphSupportsCamera) {
            if (!nodeDragMoved && kotlin.math.hypot(mouseX - nodeDragStartX, mouseY - nodeDragStartY) >= 4.0) {
                nodeDragMoved = true
                draggingNodeId = pend.nodeId
            }
            if (nodeDragMoved && draggingNodeId != null) {
                graphCamera.dragNodeBy(draggingNodeId!!, dragX.toFloat(), dragY.toFloat())
                return true
            }
        }
        if (button == 0 && draggingGraphCanvas && activeGraphSupportsCamera) {
            graphCamera.panBy(dragX.toFloat(), dragY.toFloat())
            return true
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY)
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        val dd = activeControlDropdown
        if (dd != null) {
            dd.mouseReleased()
            return true
        }
        if (button == 0) {
            if (mainScrollbar.dragging) {
                mainScrollbar.mouseReleased()
                return true
            }
            if (activeDragSliderId != null) {
                activeDragSliderId = null
                return true
            }
            val pend = pendingDragNode
            if (pend != null) {
                val wasDragged = nodeDragMoved
                pendingDragNode = null
                draggingNodeId = null
                nodeDragMoved = false
                if (!wasDragged) {
                    val nowMs = System.currentTimeMillis()
                    if (pend.doubleClickPivot != null && lastClickedNodeId == pend.nodeId && (nowMs - lastClickedNodeMs) <= 380L) {
                        lastClickedNodeId = null
                        navigateToTopologyPivot(pend.doubleClickPivot)
                    } else {
                        lastClickedNodeId = pend.nodeId
                        lastClickedNodeMs = nowMs
                        pend.onClick()
                    }
                }
                return true
            }
            if (draggingGraphCanvas) {
                draggingGraphCanvas = false
                return true
            }
        }
        return super.mouseReleased(mouseX, mouseY, button)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, delta: Double): Boolean {
        if (motion.isClosing) return true
        val dd = activeControlDropdown
        if (dd != null) {
            return dd.mouseScrolled(delta)
        }
        activeControlDropdown = null
        if (viewModel.activeTab == PanelWorkspaceTab.EOM_TOPOLOGY) {
            val ib = cachedInspectorScrollBounds
            if (ib[2] > 0 && inspectorMaxScrollY > 0.0 &&
                mouseX >= ib[0] && mouseX < ib[0] + ib[2] &&
                mouseY >= ib[1] && mouseY < ib[1] + ib[3]
            ) {
                inspectorScrollY = (inspectorScrollY - delta * 18.0).coerceIn(0.0, inspectorMaxScrollY)
                return true
            }
            if (activeGraphSupportsCamera) {
                val cb = cachedGraphCanvasBounds
                if (cb[2] > 0 && mouseX >= cb[0] && mouseX < cb[0] + cb[2] && mouseY >= cb[1] && mouseY < cb[1] + cb[3]) {
                    val factor = if (delta > 0.0) 1.14f else (1f / 1.14f)
                    graphCamera.zoomAt(factor, (mouseX - cb[0]).toFloat(), (mouseY - cb[1]).toFloat())
                    return true
                }
            }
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
            val base = if (searchSelectionAll) "" else viewModel.topologyFilterQuery
            searchSelectionAll = false
            viewModel.updateTopologyFilter((base + codePoint).take(128))
            return true
        }
        return super.charTyped(codePoint, modifiers)
    }

    override fun keyPressed(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (searchInputFocused) {
            when {
                keyCode == GLFW.GLFW_KEY_BACKSPACE -> {
                    val cur = viewModel.topologyFilterQuery
                    if (searchSelectionAll) {
                        viewModel.updateTopologyFilter("")
                        searchSelectionAll = false
                    } else if (cur.isNotEmpty()) {
                        viewModel.updateTopologyFilter(cur.dropLast(1))
                    }
                    return true
                }
                Screen.isSelectAll(keyCode) -> {
                    searchSelectionAll = true
                    return true
                }
                Screen.isPaste(keyCode) -> {
                    val pasted = Minecraft.getInstance().keyboardHandler.clipboard.filter(SharedConstants::isAllowedChatCharacter)
                    val prefix = if (searchSelectionAll) "" else viewModel.topologyFilterQuery
                    searchSelectionAll = false
                    viewModel.updateTopologyFilter((prefix + pasted).take(128))
                    return true
                }
                keyCode == GLFW.GLFW_KEY_ESCAPE || keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER -> {
                    searchInputFocused = false
                    searchSelectionAll = false
                    return true
                }
            }
        } else {
            if (activeControlDropdown != null && keyCode == GLFW.GLFW_KEY_ESCAPE) {
                activeControlDropdown = null
                return true
            }
            val pressedKey = InputConstants.getKey(keyCode, scanCode)
            if (keyCode == GLFW.GLFW_KEY_ESCAPE ||
                (pressedKey != InputConstants.UNKNOWN && EpiphySurface2DClientBootstrap.openPanelKeyMapping.key == pressedKey)
            ) {
                onClose()
                return true
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers)
    }

    override fun onClose() {
        if (motion.isClosing) {
            finishCloseNow()
        } else {
            searchInputFocused = false
            draggingGraphCanvas = false
            activeDragSliderId = null
            motion.triggerScreenExit()
        }
    }

    private fun finishCloseNow() {
        Surface2DClientEngine.clearByOwnerNamespace(PREVIEW_NAMESPACE)
        this.minecraft?.setScreen(parent)
    }

    override fun isPauseScreen(): Boolean = false

    internal fun formatHealthRowLabel(hc: PanelHealthRow): String {
        val groupKey = ControlPanelRegistry.resolveHealthGroupLabelKey(hc.groupId)
        val groupText = if (groupKey != null) {
            val resolved = tr(groupKey)
            if (resolved == groupKey) hc.groupId else resolved
        } else {
            hc.groupId
        }
        val checkKey = ControlPanelRegistry.resolveHealthCheckLabelKey(hc.groupId, hc.checkName)
        val checkText = if (checkKey != null) {
            val resolved = tr(checkKey)
            if (resolved == checkKey) hc.checkName else resolved
        } else {
            hc.checkName
        }
        return "$groupText · $checkText"
    }

    internal fun ellipsize(text: String, maxWidth: Int): String =
        PanelIndustrialWidgets.ellipsize(this.font, text, maxWidth)
}
